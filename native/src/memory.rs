//! Checked page access and dual-mapped executable allocations.

use anyhow::{Context, Result, bail};
use std::cell::RefCell;
use std::io::{BufRead, BufReader};
use std::os::fd::{AsRawFd, FromRawFd, OwnedFd};
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::{Mutex, OnceLock};

const PROT_BTI: i32 = 0x10;
const PROT_MTE: i32 = 0x20;
const MAP_FIXED_NOREPLACE: i32 = 0x100000;
const BRANCH_REACH: usize = (1 << 27) - 4096;

#[derive(Clone, Debug)]
pub struct Region {
    pub start: usize,
    pub end: usize,
    pub protection: i32,
}

pub fn page_size() -> Result<usize> {
    static PAGE_SIZE: OnceLock<usize> = OnceLock::new();
    if let Some(page) = PAGE_SIZE.get() {
        return Ok(*page);
    }
    let page = unsafe { libc::sysconf(libc::_SC_PAGESIZE) };
    if page <= 0 || !(page as usize).is_power_of_two() {
        bail!("invalid page size {page}");
    }
    let _ = PAGE_SIZE.set(page as usize);
    Ok(page as usize)
}

#[inline]
fn parse_hex_usize(bytes: &[u8]) -> Option<usize> {
    if bytes.is_empty() {
        return None;
    }
    let mut value: usize = 0;
    for &b in bytes {
        let digit = match b {
            b'0'..=b'9' => (b - b'0') as usize,
            b'a'..=b'f' => (b - b'a' + 10) as usize,
            b'A'..=b'F' => (b - b'A' + 10) as usize,
            _ => return None,
        };
        value = value.checked_mul(16)?.checked_add(digit)?;
    }
    Some(value)
}

#[inline]
fn parse_range_prefix(line: &[u8]) -> Option<(usize, usize, &[u8])> {
    let dash = line.iter().position(|&b| b == b'-')?;
    let start = parse_hex_usize(&line[..dash])?;
    let after_dash = &line[dash + 1..];
    let end_len = after_dash
        .iter()
        .position(|b| b.is_ascii_whitespace())
        .unwrap_or(after_dash.len());
    let end = parse_hex_usize(&after_dash[..end_len])?;
    Some((start, end, &after_dash[end_len..]))
}

#[inline]
fn parse_perms(rest: &[u8]) -> Result<i32> {
    let trimmed = rest
        .iter()
        .position(|b| !b.is_ascii_whitespace())
        .map(|pos| &rest[pos..])
        .unwrap_or(&[]);
    let perm_len = trimmed
        .iter()
        .position(|b| b.is_ascii_whitespace())
        .unwrap_or(trimmed.len());
    if perm_len != 4 {
        bail!("invalid process mapping");
    }
    let perms = &trimmed[..4];
    Ok(if perms[0] == b'r' { libc::PROT_READ } else { 0 }
        | if perms[1] == b'w' {
            libc::PROT_WRITE
        } else {
            0
        }
        | if perms[2] == b'x' { libc::PROT_EXEC } else { 0 })
}

pub fn mappings() -> Result<Vec<Region>> {
    let file = std::fs::File::open("/proc/self/maps").context("read process mappings")?;
    let mut reader = BufReader::with_capacity(32 * 1024, file);
    let mut line = Vec::with_capacity(256);
    let mut regions = Vec::new();
    loop {
        line.clear();
        if reader.read_until(b'\n', &mut line)? == 0 {
            break;
        }
        let Some((start, end, rest)) = parse_range_prefix(&line) else {
            continue;
        };
        if start >= end {
            bail!("invalid process mapping");
        }
        let protection = parse_perms(rest)?;
        regions.push(Region {
            start,
            end,
            protection,
        });
    }
    if regions.is_empty() {
        bail!("no process mappings");
    }
    Ok(regions)
}

fn find_mappings(range_start: usize, range_end: usize) -> Result<Vec<Region>> {
    let file = std::fs::File::open("/proc/self/maps").context("read process mappings")?;
    let mut reader = BufReader::with_capacity(32 * 1024, file);
    let mut line = Vec::with_capacity(256);
    let mut regions = Vec::new();
    loop {
        line.clear();
        if reader.read_until(b'\n', &mut line)? == 0 {
            break;
        }
        let Some((start, end, rest)) = parse_range_prefix(&line) else {
            continue;
        };
        if start >= range_end {
            break;
        }
        if end <= range_start {
            continue;
        }
        if start >= end {
            bail!("invalid process mapping");
        }
        let protection = parse_perms(rest)?;
        regions.push(Region {
            start,
            end,
            protection,
        });
    }
    Ok(regions)
}

struct InitMapsState {
    depth: usize,
    regions: Option<Vec<Region>>,
}

thread_local! {
    static INIT_MAPS_CACHE: RefCell<InitMapsState> = const {
        RefCell::new(InitMapsState {
            depth: 0,
            regions: None,
        })
    };
}

struct InitCacheGuard;

impl Drop for InitCacheGuard {
    fn drop(&mut self) {
        INIT_MAPS_CACHE.with(|cell| {
            let mut state = cell.borrow_mut();
            state.depth = state.depth.saturating_sub(1);
            if state.depth == 0 {
                state.regions = None;
            }
        });
    }
}

/// Caches `/proc/self/maps` lookups on the current thread for the duration of `f` (used during
/// `JNI_OnLoad` where LSPlant hooks multiple `libart.so` entrypoints under `ScopedSuspendAll`).
pub fn with_init_cache<T>(f: impl FnOnce() -> T) -> T {
    INIT_MAPS_CACHE.with(|cell| {
        cell.borrow_mut().depth += 1;
    });
    let _guard = InitCacheGuard;
    f()
}

fn slice_overlapping(all: &[Region], range_start: usize, range_end: usize) -> Vec<Region> {
    let idx = all.partition_point(|r| r.end <= range_start);
    let mut out = Vec::new();
    for region in &all[idx..] {
        if region.start >= range_end {
            break;
        }
        out.push(region.clone());
    }
    out
}

fn covers_range(regions: &[Region], range_start: usize, range_end: usize) -> bool {
    let mut cursor = range_start;
    for region in regions {
        if region.end <= cursor {
            continue;
        }
        if region.start > cursor {
            return false;
        }
        cursor = region.end.min(range_end);
        if cursor == range_end {
            return true;
        }
    }
    false
}

fn regions_for_range(
    range_start: usize,
    range_end: usize,
    executable: bool,
) -> Result<Vec<Region>> {
    let cached = INIT_MAPS_CACHE.with(|cell| -> Result<Option<Vec<Region>>> {
        let mut state = cell.borrow_mut();
        if state.depth == 0 {
            return Ok(None);
        }
        if state.regions.is_none() {
            state.regions = Some(mappings()?);
        }
        let overlapping = slice_overlapping(
            state.regions.as_deref().unwrap_or(&[]),
            range_start,
            range_end,
        );
        let exec_ok = !executable
            || overlapping
                .iter()
                .all(|r| r.protection & libc::PROT_EXEC != 0);
        if covers_range(&overlapping, range_start, range_end) && exec_ok {
            Ok(Some(overlapping))
        } else {
            // Refresh once in case the target lives in a mapping created or remapped after the snapshot.
            let fresh = mappings()?;
            let overlapping = slice_overlapping(&fresh, range_start, range_end);
            state.regions = Some(fresh);
            Ok(Some(overlapping))
        }
    })?;
    match cached {
        Some(regions) => Ok(regions),
        None => find_mappings(range_start, range_end),
    }
}

fn hardware_supports_guarded_pages(selected: &[Region]) -> bool {
    #[cfg(all(
        any(target_os = "linux", target_os = "android"),
        target_arch = "aarch64"
    ))]
    {
        static HWCAP2: OnceLock<libc::c_ulong> = OnceLock::new();
        let hwcap2 = *HWCAP2.get_or_init(|| unsafe { libc::getauxval(libc::AT_HWCAP2) });
        const HWCAP2_BTI: libc::c_ulong = 1 << 17;
        const HWCAP2_MTE: libc::c_ulong = 1 << 18;
        let has_mte = hwcap2 & HWCAP2_MTE != 0;
        let has_bti = hwcap2 & HWCAP2_BTI != 0;
        has_mte || (has_bti && selected.iter().any(|r| r.protection & libc::PROT_EXEC != 0))
    }
    #[cfg(not(all(
        any(target_os = "linux", target_os = "android"),
        target_arch = "aarch64"
    )))]
    {
        let _ = selected;
        true
    }
}

// Only permission changes need VmFlags; readable code and allocation-hole
// searches use maps without generating page accounting for every VMA.
fn guarded_mappings(range_start: usize, range_end: usize) -> Result<Vec<Region>> {
    let file = std::fs::File::open("/proc/self/smaps")?;
    let mut input = BufReader::with_capacity(64 * 1024, file);
    let mut line = Vec::with_capacity(256);
    let mut regions: Vec<Region> = Vec::new();
    let mut inside = false;
    loop {
        line.clear();
        if input.read_until(b'\n', &mut line)? == 0 {
            break;
        }
        if let Some(flags) = line.strip_prefix(b"VmFlags:") {
            if inside && let Some(region) = regions.last_mut() {
                for flag in flags.split(|b| b.is_ascii_whitespace()) {
                    region.protection |= match flag {
                        b"bt" => PROT_BTI,
                        b"mt" => PROT_MTE,
                        _ => 0,
                    };
                }
            }
            continue;
        }
        if line.first().is_some_and(u8::is_ascii_hexdigit)
            && let Some((low, high, rest)) = parse_range_prefix(&line)
        {
            if low >= range_end {
                break;
            }
            inside = high > range_start;
            if inside {
                if low >= high {
                    bail!("invalid process mapping");
                }
                let protection = parse_perms(rest)?;
                regions.push(Region {
                    start: low,
                    end: high,
                    protection,
                });
            }
        }
    }
    if regions.is_empty() {
        bail!("no process mappings");
    }
    Ok(regions)
}

#[cfg(test)]
fn parse_mappings(text: &str) -> Result<Vec<Region>> {
    let mut regions: Vec<Region> = Vec::new();
    for line in text.lines() {
        if let Some(flags) = line.strip_prefix("VmFlags:") {
            if let Some(region) = regions.last_mut() {
                for flag in flags.split_whitespace() {
                    region.protection |= match flag {
                        "bt" => PROT_BTI,
                        "mt" => PROT_MTE,
                        _ => 0,
                    };
                }
            }
            continue;
        }
        let Some((start, end, rest)) = parse_range_prefix(line.as_bytes()) else {
            continue;
        };
        if start >= end {
            bail!("invalid process mapping");
        }
        let protection = parse_perms(rest)?;
        regions.push(Region {
            start,
            end,
            protection,
        });
    }
    if regions.is_empty() {
        bail!("no process mappings");
    }
    Ok(regions)
}

static SMAPS_CACHE: Mutex<Vec<Region>> = Mutex::new(Vec::new());

fn fill_guarded_protections(selected: &mut [Region]) -> Result<()> {
    let (Some(first), Some(last)) = (selected.first(), selected.last()) else {
        return Ok(());
    };
    if !hardware_supports_guarded_pages(selected) {
        return Ok(());
    }
    let (range_start, range_end) = (first.start, last.end);
    {
        let cache = SMAPS_CACHE.lock().unwrap();
        let all_hit = selected.iter().all(|region| {
            cache.iter().any(|cached| {
                cached.start <= region.start
                    && cached.end >= region.end
                    && (cached.protection & 0x7) == (region.protection & 0x7)
            })
        });
        if all_hit {
            for region in selected.iter_mut() {
                if let Some(cached) = cache.iter().find(|cached| {
                    cached.start <= region.start
                        && cached.end >= region.end
                        && (cached.protection & 0x7) == (region.protection & 0x7)
                }) {
                    region.protection = cached.protection;
                }
            }
            return Ok(());
        }
    }

    let guarded = guarded_mappings(range_start, range_end)?;
    for region in selected.iter_mut() {
        if let Some(original) = guarded
            .iter()
            .find(|original| original.start <= region.start && original.end >= region.end)
        {
            region.protection = original.protection;
        } else {
            bail!("mapping changed during permission acquisition");
        }
    }
    if let (Some(g_first), Some(g_last)) = (guarded.first(), guarded.last()) {
        let mut cache = SMAPS_CACHE.lock().unwrap();
        cache.retain(|r| r.end <= g_first.start || r.start >= g_last.end);
        cache.extend(guarded);
    }
    Ok(())
}

pub struct Access {
    regions: Vec<Region>,
    changed: usize,
}

impl Access {
    pub fn acquire(address: usize, size: usize, extra: i32, executable: bool) -> Result<Self> {
        let page = page_size()?;
        let end = address.checked_add(size).context("memory range overflow")?;
        if size == 0 || address == 0 {
            bail!("empty memory range");
        }
        let mut cursor = address;
        let mut selected = Vec::new();
        for region in regions_for_range(address, end, executable)? {
            if region.end <= cursor {
                continue;
            }
            if region.start > cursor {
                break;
            }
            if executable && region.protection & libc::PROT_EXEC == 0 {
                bail!("target is not executable");
            }
            let limit = region.end.min(end);
            if region.protection & extra != extra {
                selected.push(Region {
                    start: cursor & !(page - 1),
                    end: limit.checked_add(page - 1).context("page overflow")? & !(page - 1),
                    protection: region.protection,
                });
            }
            cursor = limit;
            if cursor == end {
                break;
            }
        }
        if cursor != end {
            bail!("unmapped memory at {cursor:#x}");
        }
        fill_guarded_protections(&mut selected)?;
        let mut access = Self {
            regions: selected,
            changed: 0,
        };
        for region in &access.regions {
            if unsafe {
                libc::mprotect(
                    region.start as *mut _,
                    region.end - region.start,
                    region.protection | extra,
                )
            } != 0
            {
                let error = std::io::Error::last_os_error();
                access.restore()?;
                return Err(error).context("change code page permissions");
            }
            access.changed += 1;
        }
        Ok(access)
    }

    pub fn restore(&mut self) -> Result<()> {
        while self.changed != 0 {
            let region = &self.regions[self.changed - 1];
            if unsafe {
                libc::mprotect(
                    region.start as *mut _,
                    region.end - region.start,
                    region.protection,
                )
            } != 0
            {
                return Err(std::io::Error::last_os_error())
                    .context("restore code page permissions");
            }
            self.changed -= 1;
        }
        Ok(())
    }
}

impl Drop for Access {
    fn drop(&mut self) {
        if let Err(error) = self.restore() {
            crate::loge!("native memory: {error:#}");
        }
    }
}

pub fn read(address: usize, size: usize, executable: bool) -> Result<Vec<u8>> {
    let mut access = Access::acquire(address, size, libc::PROT_READ, executable)?;
    let data = unsafe { std::slice::from_raw_parts(address as *const u8, size) }.to_vec();
    access.restore()?;
    Ok(data)
}

pub struct CodeMemory {
    writable: usize,
    pub executable: usize,
    size: usize,
}

static NEAR_ALLOC_HINT: AtomicUsize = AtomicUsize::new(0);

impl CodeMemory {
    pub fn allocate(near: Option<usize>, required: bool) -> Result<Self> {
        let size = page_size()?;
        let raw_fd = unsafe {
            libc::syscall(
                libc::SYS_memfd_create,
                c"selfhook-inline-hook".as_ptr(),
                libc::MFD_CLOEXEC,
            )
        };
        if raw_fd < 0 {
            return Err(std::io::Error::last_os_error()).context("memfd_create");
        }
        let fd = unsafe { OwnedFd::from_raw_fd(raw_fd as i32) };
        if unsafe { libc::ftruncate(fd.as_raw_fd(), size as libc::off_t) } != 0 {
            return Err(std::io::Error::last_os_error()).context("size executable mapping");
        }
        let writable = unsafe {
            libc::mmap(
                std::ptr::null_mut(),
                size,
                libc::PROT_READ | libc::PROT_WRITE,
                libc::MAP_SHARED,
                fd.as_raw_fd(),
                0,
            )
        };
        if writable == libc::MAP_FAILED {
            return Err(std::io::Error::last_os_error()).context("map writable alias");
        }
        let rx = |hint: usize, fixed: bool| unsafe {
            libc::mmap(
                hint as *mut _,
                size,
                libc::PROT_READ | libc::PROT_EXEC,
                libc::MAP_SHARED | if fixed { MAP_FIXED_NOREPLACE } else { 0 },
                fd.as_raw_fd(),
                0,
            )
        };
        let allocate_rx = || -> Result<usize> {
            if let Some(near) = near {
                let fits = |address: usize| address.abs_diff(near) < BRANCH_REACH;
                let cached = NEAR_ALLOC_HINT.load(Ordering::Relaxed);
                if cached != 0 && (cached & (size - 1)) == 0 && fits(cached) {
                    let p = rx(cached, true);
                    if p != libc::MAP_FAILED {
                        let addr = p as usize;
                        if fits(addr) {
                            NEAR_ALLOC_HINT.store(addr.wrapping_add(size), Ordering::Relaxed);
                            return Ok(addr);
                        }
                        unsafe {
                            libc::munmap(p, size);
                        }
                    }
                }
                let hint = near & !(size - 1);
                let p = rx(hint, false);
                if p != libc::MAP_FAILED {
                    let addr = p as usize;
                    if fits(addr) {
                        NEAR_ALLOC_HINT.store(addr.wrapping_add(size), Ordering::Relaxed);
                        return Ok(addr);
                    }
                    unsafe {
                        libc::munmap(p, size);
                    }
                }
                let regions = mappings()?;
                let low = near.saturating_sub(BRANCH_REACH).max(size);
                let high = near.saturating_add(BRANCH_REACH);
                let mut candidates = Vec::new();
                for pair in regions.windows(2) {
                    let start = pair[0].end.max(low).saturating_add(size - 1) & !(size - 1);
                    let end = pair[1].start.min(high) & !(size - 1);
                    if end.saturating_sub(start) >= size {
                        candidates.push(hint.clamp(start, end - size));
                    }
                }
                candidates.sort_unstable_by_key(|address| address.abs_diff(near));
                for address in candidates {
                    let p = rx(address, true);
                    if p != libc::MAP_FAILED {
                        let addr = p as usize;
                        if fits(addr) {
                            NEAR_ALLOC_HINT.store(addr.wrapping_add(size), Ordering::Relaxed);
                            return Ok(addr);
                        }
                        unsafe {
                            libc::munmap(p, size);
                        }
                    }
                }
            }
            if required {
                bail!("no executable memory within branch reach");
            }
            let p = rx(0, false);
            if p == libc::MAP_FAILED {
                return Err(std::io::Error::last_os_error()).context("map executable alias");
            }
            Ok(p as usize)
        };
        match allocate_rx() {
            Ok(executable) => Ok(Self {
                writable: writable as usize,
                executable,
                size,
            }),
            Err(error) => {
                unsafe {
                    libc::munmap(writable, size);
                }
                Err(error)
            }
        }
    }

    pub fn publish(&self, code: &[u8]) -> Result<()> {
        if code.len() > self.size {
            bail!("generated code exceeds allocation");
        }
        unsafe {
            std::ptr::copy_nonoverlapping(code.as_ptr(), self.writable as *mut u8, code.len());
        }
        synchronize(self.writable, self.executable, code.len());
        if unsafe { libc::mprotect(self.writable as *mut _, self.size, libc::PROT_READ) } != 0 {
            return Err(std::io::Error::last_os_error()).context("seal writable code alias");
        }
        Ok(())
    }
}

impl Drop for CodeMemory {
    fn drop(&mut self) {
        unsafe {
            libc::munmap(self.writable as *mut _, self.size);
            libc::munmap(self.executable as *mut _, self.size);
        }
    }
}

pub fn synchronize(writable: usize, executable: usize, size: usize) {
    #[cfg(target_arch = "aarch64")]
    unsafe {
        use core::arch::asm;
        let ctr: usize;
        asm!("mrs {ctr}, ctr_el0", ctr = out(reg) ctr, options(nomem, nostack, preserves_flags));
        if ctr & (1 << 28) == 0 {
            let line = 4 << ((ctr >> 16) & 15);
            let mut address = writable & !(line - 1);
            while address < writable + size {
                asm!("dc cvau, {addr}", addr = in(reg) address, options(nostack, preserves_flags));
                address += line;
            }
        }
        asm!("dsb ish", options(nostack, preserves_flags));
        if ctr & (1 << 29) == 0 {
            let line = 4 << (ctr & 15);
            let mut address = executable & !(line - 1);
            while address < executable + size {
                asm!("ic ivau, {addr}", addr = in(reg) address, options(nostack, preserves_flags));
                address += line;
            }
        }
        asm!("dsb ish", "isb", options(nostack, preserves_flags));
    }
    #[cfg(not(target_arch = "aarch64"))]
    {
        let _ = (writable, executable, size);
        std::sync::atomic::fence(std::sync::atomic::Ordering::SeqCst);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn preserves_guarded_mapping_attributes() {
        let maps = parse_mappings("1000-2000 --xp 0000 00:00 0 /libart.so\nVmFlags: ex bt\n2000-3000 r--p 0000 00:00 0\nVmFlags: rd mt\n").unwrap();
        assert_eq!(maps[0].protection, libc::PROT_EXEC | PROT_BTI);
        assert_eq!(maps[1].protection, libc::PROT_READ | PROT_MTE);
    }

    #[test]
    fn aliases_share_bytes_and_permissions_are_restored_across_pages() {
        let memory = CodeMemory::allocate(None, false).unwrap();
        memory.publish(&[1, 2, 3, 4]).unwrap();
        assert_eq!(read(memory.executable, 4, true).unwrap(), [1, 2, 3, 4]);
        let page = page_size().unwrap();
        let p = unsafe {
            libc::mmap(
                std::ptr::null_mut(),
                page * 2,
                libc::PROT_READ,
                libc::MAP_PRIVATE | libc::MAP_ANONYMOUS,
                -1,
                0,
            )
        };
        assert_ne!(p, libc::MAP_FAILED);
        let address = p as usize;
        let mut access = Access::acquire(address + page - 4, 8, libc::PROT_WRITE, false).unwrap();
        unsafe {
            std::ptr::write_bytes((address + page - 4) as *mut u8, 0x42, 8);
        }
        access.restore().unwrap();
        let regions = mappings().unwrap();
        for addr in [address, address + page] {
            assert_eq!(
                regions
                    .iter()
                    .find(|r| r.start <= addr && addr < r.end)
                    .unwrap()
                    .protection,
                libc::PROT_READ
            );
        }
        unsafe {
            libc::munmap(p, page * 2);
        }
    }

    #[test]
    fn init_cache_serves_existing_and_newly_mapped_regions() {
        let first = CodeMemory::allocate(None, false).unwrap();
        first.publish(&[0xde, 0xad, 0xbe, 0xef]).unwrap();
        with_init_cache(|| {
            assert_eq!(
                read(first.executable, 4, true).unwrap(),
                [0xde, 0xad, 0xbe, 0xef]
            );
            // Mapping created while init cache is active must still resolve via cache refresh.
            let second = CodeMemory::allocate(Some(first.executable), false).unwrap();
            second.publish(&[0xca, 0xfe, 0xba, 0xbe]).unwrap();
            assert_eq!(
                read(second.executable, 4, true).unwrap(),
                [0xca, 0xfe, 0xba, 0xbe]
            );
            assert!(second.executable.abs_diff(first.executable) < BRANCH_REACH);
        });
        INIT_MAPS_CACHE.with(|cell| assert!(cell.borrow().regions.is_none()));
    }
}

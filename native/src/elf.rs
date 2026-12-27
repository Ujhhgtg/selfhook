//! Cached symbol lookup in the actual loaded ART library, including its optional
//! XZ-compressed `.gnu_debugdata` mini ELF.

use crate::loge;
use libc::c_int;
#[cfg(target_os = "android")]
use std::ffi::CStr;
#[cfg(unix)]
use std::os::fd::AsRawFd;
use std::{
    ffi::c_void,
    ops::Deref,
    sync::{Once, OnceLock},
};

#[cfg(target_pointer_width = "64")]
mod elf_types {
    pub type Half = u16;
    pub type Word = u32;
    pub type Xword = u64;
    pub type Addr = u64;
    pub type Off = u64;
    pub const SHT_SYMTAB: Word = 2;
    pub const SHT_DYNSYM: Word = 11;
    #[derive(Clone, Copy)]
    #[repr(C)]
    pub struct Ehdr {
        pub e_ident: [u8; 16],
        pub e_type: Half,
        pub e_machine: Half,
        pub e_version: Word,
        pub e_entry: Addr,
        pub e_phoff: Off,
        pub e_shoff: Off,
        pub e_flags: Word,
        pub e_ehsize: Half,
        pub e_phentsize: Half,
        pub e_phnum: Half,
        pub e_shentsize: Half,
        pub e_shnum: Half,
        pub e_shstrndx: Half,
    }
    #[derive(Clone, Copy)]
    #[repr(C)]
    pub struct Shdr {
        pub sh_name: Word,
        pub sh_type: Word,
        pub sh_flags: Xword,
        pub sh_addr: Addr,
        pub sh_offset: Off,
        pub sh_size: Xword,
        pub sh_link: Word,
        pub sh_info: Word,
        pub sh_addralign: Xword,
        pub sh_entsize: Xword,
    }
    #[derive(Clone, Copy)]
    #[repr(C)]
    pub struct Sym {
        pub st_name: Word,
        pub st_info: u8,
        pub st_other: u8,
        pub st_shndx: Half,
        pub st_value: Addr,
        pub st_size: Xword,
    }
}

#[cfg(target_pointer_width = "32")]
mod elf_types {
    pub type Half = u16;
    pub type Word = u32;
    pub type Xword = u32;
    pub type Addr = u32;
    pub type Off = u32;
    pub const SHT_SYMTAB: Word = 2;
    pub const SHT_DYNSYM: Word = 11;
    #[derive(Clone, Copy)]
    #[repr(C)]
    pub struct Ehdr {
        pub e_ident: [u8; 16],
        pub e_type: Half,
        pub e_machine: Half,
        pub e_version: Word,
        pub e_entry: Addr,
        pub e_phoff: Off,
        pub e_shoff: Off,
        pub e_flags: Word,
        pub e_ehsize: Half,
        pub e_phentsize: Half,
        pub e_phnum: Half,
        pub e_shentsize: Half,
        pub e_shnum: Half,
        pub e_shstrndx: Half,
    }
    #[derive(Clone, Copy)]
    #[repr(C)]
    pub struct Shdr {
        pub sh_name: Word,
        pub sh_type: Word,
        pub sh_flags: Xword,
        pub sh_addr: Addr,
        pub sh_offset: Off,
        pub sh_size: Xword,
        pub sh_link: Word,
        pub sh_info: Word,
        pub sh_addralign: Xword,
        pub sh_entsize: Xword,
    }
    #[derive(Clone, Copy)]
    #[repr(C)]
    pub struct Sym {
        pub st_name: Word,
        pub st_info: u8,
        pub st_other: u8,
        pub st_shndx: Half,
        pub st_value: Addr,
        pub st_size: Xword,
    }
}

use elf_types::{Ehdr, SHT_DYNSYM, SHT_SYMTAB, Shdr, Sym};

struct ElfFile<'a> {
    data: &'a [u8],
    header: Ehdr,
}

impl<'a> ElfFile<'a> {
    fn from_slice(data: &'a [u8]) -> Option<Self> {
        let header: Ehdr = unsafe { read_record(data, 0)? };
        let ident = &header.e_ident;
        let class = if cfg!(target_pointer_width = "64") {
            2
        } else {
            1
        };
        let endian = if cfg!(target_endian = "little") { 1 } else { 2 };
        if ident[..4] != *b"\x7fELF"
            || ident[4] != class
            || ident[5] != endian
            || ident[6] != 1
            || header.e_version != 1
            || usize::from(header.e_ehsize) < size_of::<Ehdr>()
            || usize::from(header.e_shentsize) < size_of::<Shdr>()
            || header.e_shnum == 0
        {
            return None;
        }
        let section_start = usize::try_from(header.e_shoff).ok()?;
        let section_size =
            usize::from(header.e_shentsize).checked_mul(usize::from(header.e_shnum))?;
        data.get(section_start..section_start.checked_add(section_size)?)?;
        Some(Self { data, header })
    }

    fn shdr(&self, index: usize) -> Option<Shdr> {
        if index >= usize::from(self.header.e_shnum) {
            return None;
        }
        let offset = usize::try_from(self.header.e_shoff)
            .ok()?
            .checked_add(index.checked_mul(usize::from(self.header.e_shentsize))?)?;
        unsafe { read_record(self.data, offset) }
    }

    fn section_data(&self, section: &Shdr) -> Option<&'a [u8]> {
        let start = usize::try_from(section.sh_offset).ok()?;
        let size = usize::try_from(section.sh_size).ok()?;
        self.data.get(start..start.checked_add(size)?)
    }

    fn find_section(&self, name: &str) -> Option<&'a [u8]> {
        let names = self.section_data(&self.shdr(usize::from(self.header.e_shstrndx))?)?;
        for index in 0..usize::from(self.header.e_shnum) {
            let section = self.shdr(index)?;
            if string_at(names, section.sh_name as usize) == Some(name.as_bytes()) {
                return self.section_data(&section);
            }
        }
        None
    }
}

unsafe fn read_record<T: Copy>(data: &[u8], offset: usize) -> Option<T> {
    let bytes = data.get(offset..offset.checked_add(size_of::<T>())?)?;
    Some(unsafe { bytes.as_ptr().cast::<T>().read_unaligned() })
}

fn string_at(strings: &[u8], offset: usize) -> Option<&[u8]> {
    let tail = strings.get(offset..)?;
    Some(&tail[..tail.iter().position(|&byte| byte == 0)?])
}

enum ElfBacking {
    #[cfg(unix)]
    Mapped {
        ptr: *const u8,
        len: usize,
    },
    Owned(Vec<u8>),
}

// SAFETY: `Mapped` points to an immutable read-only `MAP_PRIVATE` mapping valid until `Drop`.
unsafe impl Send for ElfBacking {}
unsafe impl Sync for ElfBacking {}

impl ElfBacking {
    #[cfg(unix)]
    fn mmap_file(path: &str) -> Option<Self> {
        let file = std::fs::File::open(path).ok()?;
        let len = usize::try_from(file.metadata().ok()?.len()).ok()?;
        if len == 0 {
            return None;
        }
        let ptr = unsafe {
            libc::mmap(
                std::ptr::null_mut(),
                len,
                libc::PROT_READ,
                libc::MAP_PRIVATE,
                file.as_raw_fd(),
                0,
            )
        };
        if ptr == libc::MAP_FAILED {
            return None;
        }
        Some(Self::Mapped {
            ptr: ptr.cast::<u8>(),
            len,
        })
    }
}

impl Deref for ElfBacking {
    type Target = [u8];

    fn deref(&self) -> &[u8] {
        match self {
            #[cfg(unix)]
            Self::Mapped { ptr, len } => unsafe { std::slice::from_raw_parts(*ptr, *len) },
            Self::Owned(bytes) => bytes,
        }
    }
}

impl Drop for ElfBacking {
    fn drop(&mut self) {
        #[cfg(unix)]
        if let Self::Mapped { ptr, len } = *self {
            unsafe {
                libc::munmap(ptr as *mut c_void, len);
            }
        }
    }
}

#[derive(Clone, Copy)]
struct IndexedSym {
    str_start: usize,
    name_len: u32,
    value: usize,
    is_abs: bool,
}

#[derive(Clone, Copy, Default)]
struct Bucket {
    hash: u32,
    entry_plus_one: u32,
}

struct IndexedElf {
    data: ElfBacking,
    entries: Vec<IndexedSym>,
    buckets: Vec<Bucket>,
    mask: usize,
}

#[inline]
fn fnv1a64(bytes: &[u8]) -> u64 {
    let mut hash: u64 = 0xcbf2_9ce4_8422_2325;
    for &byte in bytes {
        hash ^= u64::from(byte);
        hash = hash.wrapping_mul(0x0000_0100_0000_01b3);
    }
    hash
}

#[inline]
fn fold_hash(hash: u64) -> u32 {
    (hash ^ (hash >> 32)) as u32
}

impl IndexedElf {
    fn from_backing(data: ElfBacking) -> Option<Self> {
        const SHT_STRTAB: u32 = 3;
        const SHN_UNDEF: u16 = 0;
        const SHN_ABS: u16 = 0xfff1;

        let slice: &[u8] = &data;
        let elf = ElfFile::from_slice(slice)?;
        let shnum = usize::from(elf.header.e_shnum);

        // Collect valid symbol table sections in priority order (SHT_DYNSYM before SHT_SYMTAB).
        let mut tables: Vec<(usize, usize, usize, usize, usize)> = Vec::new();
        let mut raw_count: usize = 0;
        for kind in [SHT_DYNSYM, SHT_SYMTAB] {
            for index in 0..shnum {
                let Some(section) = elf.shdr(index) else {
                    continue;
                };
                if section.sh_type != kind {
                    continue;
                }
                let Some(str_index) = usize::try_from(section.sh_link).ok() else {
                    continue;
                };
                let Some(strings) = elf.shdr(str_index) else {
                    continue;
                };
                if strings.sh_type != SHT_STRTAB {
                    continue;
                }
                let Some(str_start) = usize::try_from(strings.sh_offset).ok() else {
                    continue;
                };
                let Some(str_size) = usize::try_from(strings.sh_size).ok() else {
                    continue;
                };
                let Some(str_end) = str_start.checked_add(str_size) else {
                    continue;
                };
                if slice.get(str_start..str_end).is_none() {
                    continue;
                }
                let Some(sym_start) = usize::try_from(section.sh_offset).ok() else {
                    continue;
                };
                let Some(sym_size) = usize::try_from(section.sh_size).ok() else {
                    continue;
                };
                let Some(sym_end) = sym_start.checked_add(sym_size) else {
                    continue;
                };
                if slice.get(sym_start..sym_end).is_none() {
                    continue;
                }
                let Some(stride) = usize::try_from(section.sh_entsize).ok() else {
                    continue;
                };
                if stride < size_of::<Sym>() || sym_size % stride != 0 {
                    continue;
                }
                raw_count = raw_count.saturating_add(sym_size / stride);
                tables.push((sym_start, sym_size, stride, str_start, str_size));
            }
        }

        let mut entries = Vec::with_capacity(raw_count);
        let bucket_cap = if raw_count == 0 {
            0
        } else {
            raw_count
                .saturating_mul(2)
                .checked_next_power_of_two()
                .unwrap_or(1 << 24)
                .max(64)
        };
        let mut buckets = vec![Bucket::default(); bucket_cap];
        let mask = bucket_cap.saturating_sub(1);

        for (sym_start, sym_size, stride, str_start, str_size) in tables {
            let symbols = &slice[sym_start..sym_start + sym_size];
            let names = &slice[str_start..str_start + str_size];
            for offset in (0..symbols.len()).step_by(stride) {
                let Some(symbol): Option<Sym> = (unsafe { read_record(symbols, offset) }) else {
                    continue;
                };
                if symbol.st_value == 0
                    || symbol.st_shndx == SHN_UNDEF
                    || (usize::from(symbol.st_shndx) >= shnum && symbol.st_shndx != SHN_ABS)
                {
                    continue;
                }
                let name_off = symbol.st_name as usize;
                let Some(tail) = names.get(name_off..) else {
                    continue;
                };
                // Single pass over the symbol name: find the NUL terminator and compute FNV-1a.
                let mut hash: u64 = 0xcbf2_9ce4_8422_2325;
                let mut found_len = None;
                for (i, &byte) in tail.iter().enumerate() {
                    if byte == 0 {
                        found_len = Some(i);
                        break;
                    }
                    hash ^= u64::from(byte);
                    hash = hash.wrapping_mul(0x0000_0100_0000_01b3);
                }
                let Some(name_len) = found_len else {
                    continue;
                };
                let Ok(name_len_u32) = u32::try_from(name_len) else {
                    continue;
                };
                let Ok(entry_idx) = u32::try_from(entries.len()) else {
                    break;
                };
                let Some(entry_plus_one) = entry_idx.checked_add(1) else {
                    break;
                };
                let abs_str = str_start + name_off;
                let name_bytes = &slice[abs_str..abs_str + name_len];
                entries.push(IndexedSym {
                    str_start: abs_str,
                    name_len: name_len_u32,
                    value: symbol.st_value as usize,
                    is_abs: symbol.st_shndx == SHN_ABS,
                });

                if !buckets.is_empty() {
                    let hash32 = fold_hash(hash);
                    let mut slot = (hash as usize) & mask;
                    loop {
                        let bucket = buckets[slot];
                        if bucket.entry_plus_one == 0 {
                            buckets[slot] = Bucket {
                                hash: hash32,
                                entry_plus_one,
                            };
                            break;
                        }
                        if bucket.hash == hash32 {
                            let existing = &entries[(bucket.entry_plus_one - 1) as usize];
                            if existing.name_len == name_len_u32
                                && &slice[existing.str_start..existing.str_start + name_len]
                                    == name_bytes
                            {
                                // Preserve first occurrence priority.
                                break;
                            }
                        }
                        slot = (slot + 1) & mask;
                    }
                }
            }
        }

        Some(Self {
            data,
            entries,
            buckets,
            mask,
        })
    }

    fn find(&self, target: &[u8], prefix: bool) -> Option<(usize, bool)> {
        let slice: &[u8] = &self.data;
        if !prefix {
            if self.buckets.is_empty() {
                return None;
            }
            let hash = fnv1a64(target);
            let hash32 = fold_hash(hash);
            let mut slot = (hash as usize) & self.mask;
            loop {
                let bucket = self.buckets[slot];
                if bucket.entry_plus_one == 0 {
                    return None;
                }
                if bucket.hash == hash32 {
                    let entry = &self.entries[(bucket.entry_plus_one - 1) as usize];
                    if entry.name_len as usize == target.len()
                        && &slice[entry.str_start..entry.str_start + target.len()] == target
                    {
                        return Some((entry.value, entry.is_abs));
                    }
                }
                slot = (slot + 1) & self.mask;
            }
        }

        for entry in &self.entries {
            if entry.name_len as usize >= target.len()
                && &slice[entry.str_start..entry.str_start + target.len()] == target
            {
                return Some((entry.value, entry.is_abs));
            }
        }
        None
    }

    fn find_section(&self, name: &str) -> Option<&[u8]> {
        ElfFile::from_slice(&self.data)?.find_section(name)
    }
}

pub struct ArtSymbolResolver {
    base: usize,
    main: IndexedElf,
    debug_data: OnceLock<Option<IndexedElf>>,
}

impl ArtSymbolResolver {
    #[cfg(target_os = "android")]
    pub fn load() -> Option<Self> {
        let library = find_art_library()?;
        let data = ElfBacking::mmap_file(&library.path)?;
        let main = IndexedElf::from_backing(data)?;
        Some(Self {
            base: library.base,
            main,
            debug_data: OnceLock::new(),
        })
    }

    pub fn resolve(&self, name: &str, prefix: bool) -> usize {
        if name.is_empty() {
            return 0;
        }
        let target = name.as_bytes();
        let symbol = self.main.find(target, prefix).or_else(|| {
            let debug = self.debug_data.get_or_init(|| {
                let compressed = self.main.find_section(".gnu_debugdata")?;
                let bytes = decompress_xz(compressed)?;
                IndexedElf::from_backing(ElfBacking::Owned(bytes))
            });
            debug.as_ref()?.find(target, prefix)
        });
        let Some((value, is_abs)) = symbol else {
            return 0;
        };
        if is_abs {
            value
        } else {
            self.base.checked_add(value).unwrap_or(0)
        }
    }
}

#[cfg(target_os = "android")]
struct ArtLibrary {
    base: usize,
    path: String,
}

#[cfg(target_os = "android")]
extern "C" fn phdr_callback(
    info: *mut libc::dl_phdr_info,
    _size: libc::size_t,
    data: *mut c_void,
) -> c_int {
    let result = unsafe { &mut *(data as *mut Option<ArtLibrary>) };
    let info = unsafe { &*info };
    if info.dlpi_name.is_null() {
        return 0;
    }
    let Ok(path) = (unsafe { CStr::from_ptr(info.dlpi_name) }).to_str() else {
        return 0;
    };
    let name = path.rsplit('/').next().unwrap_or(path);
    if name == "libart.so" || name == "libartd.so" {
        *result = Some(ArtLibrary {
            base: info.dlpi_addr as usize,
            path: path.to_owned(),
        });
        return 1;
    }
    0
}

#[cfg(target_os = "android")]
fn find_art_library() -> Option<ArtLibrary> {
    let mut result: Option<ArtLibrary> = None;
    unsafe { libc::dl_iterate_phdr(Some(phdr_callback), &mut result as *mut _ as *mut c_void) };
    result
}

#[repr(C)]
struct XzBuffer {
    input: *const u8,
    in_pos: usize,
    in_size: usize,
    output: *mut u8,
    out_pos: usize,
    out_size: usize,
}

unsafe extern "C" {
    fn xz_crc32_init();
    fn xz_crc32(buf: *const u8, size: usize, crc: u32) -> u32;
    fn xz_crc64_init();
    fn xz_dec_init(mode: c_int, dict_max: u32) -> *mut c_void;
    fn xz_dec_run(decoder: *mut c_void, buffer: *mut XzBuffer) -> c_int;
    fn xz_dec_end(decoder: *mut c_void);
}

fn ensure_xz_crc_tables() {
    static CRC_TABLES: Once = Once::new();
    CRC_TABLES.call_once(|| unsafe {
        xz_crc32_init();
        xz_crc64_init();
    });
}

fn decode_xz_vli(data: &[u8], pos: &mut usize) -> Option<u64> {
    let mut value: u64 = 0;
    for shift in (0..63).step_by(7) {
        let byte = *data.get(*pos)?;
        *pos += 1;
        value |= u64::from(byte & 0x7f) << shift;
        if byte & 0x80 == 0 {
            return Some(value);
        }
    }
    None
}

/// Reads the exact uncompressed size from a single-stream XZ Footer + Index
/// (both CRC32-verified) so `XZ_SINGLE` can allocate the exact buffer in one shot.
fn xz_uncompressed_size(input: &[u8], max_size: usize) -> Option<usize> {
    ensure_xz_crc_tables();

    // Trim optional 4-byte-aligned trailing stream padding.
    let mut end = input.len();
    while end >= 4 && input[end - 4..end] == [0, 0, 0, 0] {
        end -= 4;
    }
    if end < 24 {
        return None;
    }

    let footer = &input[end - 12..end];
    if &footer[10..12] != b"YZ" {
        return None;
    }
    let footer_crc = u32::from_le_bytes(footer[0..4].try_into().ok()?);
    if unsafe { xz_crc32(footer[4..10].as_ptr(), 6, 0) } != footer_crc {
        return None;
    }

    let backward_words = u32::from_le_bytes(footer[4..8].try_into().ok()?) as usize;
    let index_size = backward_words.checked_add(1)?.checked_mul(4)?;
    let index_end = end - 12;
    let index_start = index_end.checked_sub(index_size)?;
    if index_start < 12 || index_size < 8 {
        return None;
    }

    let index = &input[index_start..index_end];
    if index[0] != 0x00 {
        return None;
    }
    let body = &index[..index.len() - 4];
    let index_crc = u32::from_le_bytes(index[index.len() - 4..].try_into().ok()?);
    if unsafe { xz_crc32(body.as_ptr(), body.len(), 0) } != index_crc {
        return None;
    }

    let mut pos = 1;
    let record_count = decode_xz_vli(body, &mut pos)?;
    let mut total: u64 = 0;
    for _ in 0..record_count {
        let _unpadded = decode_xz_vli(body, &mut pos)?;
        let uncompressed = decode_xz_vli(body, &mut pos)?;
        total = total.checked_add(uncompressed)?;
        if total > max_size as u64 {
            return None;
        }
    }

    let padding = &body[pos..];
    if padding.len() > 3 || padding.iter().any(|&b| b != 0) {
        return None;
    }
    usize::try_from(total).ok().filter(|&n| n > 0)
}

fn decompress_xz(input: &[u8]) -> Option<Vec<u8>> {
    ensure_xz_crc_tables();
    const XZ_SINGLE: c_int = 0;
    const XZ_STREAM_END: c_int = 1;
    const XZ_BUF_ERROR: c_int = 8;
    let decoder = unsafe { xz_dec_init(XZ_SINGLE, 0) };
    if decoder.is_null() {
        loge!("XZ decoder allocation failed");
        return None;
    }
    const MAX_SIZE: usize = 64 * 1024 * 1024;
    let mut size = xz_uncompressed_size(input, MAX_SIZE)
        .unwrap_or_else(|| input.len().saturating_mul(8).clamp(65536, MAX_SIZE));
    let decoded = loop {
        let mut output = vec![0u8; size];
        let mut buffer = XzBuffer {
            input: input.as_ptr(),
            in_pos: 0,
            in_size: input.len(),
            output: output.as_mut_ptr(),
            out_pos: 0,
            out_size: output.len(),
        };
        let result = unsafe { xz_dec_run(decoder, &mut buffer) };
        if result == XZ_STREAM_END && buffer.in_pos == input.len() {
            output.truncate(buffer.out_pos);
            break Some(output);
        }
        if result == XZ_BUF_ERROR && size < MAX_SIZE {
            size = (size * 2).min(MAX_SIZE);
            continue;
        }
        loge!("XZ decompress error {result}");
        break None;
    };
    unsafe { xz_dec_end(decoder) };
    decoded
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::mem::offset_of;

    fn put<const N: usize>(data: &mut [u8], offset: usize, value: [u8; N]) {
        data[offset..offset + N].copy_from_slice(&value);
    }

    fn fixture(debug_data: &[u8]) -> Vec<u8> {
        let sections = size_of::<Ehdr>() + 1;
        let mut data = vec![0u8; sections + 7 * size_of::<Shdr>()];
        data[..7].copy_from_slice(&[
            0x7f,
            b'E',
            b'L',
            b'F',
            if cfg!(target_pointer_width = "64") {
                2
            } else {
                1
            },
            if cfg!(target_endian = "little") { 1 } else { 2 },
            1,
        ]);
        put(&mut data, offset_of!(Ehdr, e_version), 1u32.to_ne_bytes());
        put(
            &mut data,
            offset_of!(Ehdr, e_ehsize),
            (size_of::<Ehdr>() as u16).to_ne_bytes(),
        );
        put(
            &mut data,
            offset_of!(Ehdr, e_shoff),
            (sections as elf_types::Off).to_ne_bytes(),
        );
        put(
            &mut data,
            offset_of!(Ehdr, e_shentsize),
            (size_of::<Shdr>() as u16).to_ne_bytes(),
        );
        put(&mut data, offset_of!(Ehdr, e_shnum), 7u16.to_ne_bytes());
        put(&mut data, offset_of!(Ehdr, e_shstrndx), 5u16.to_ne_bytes());

        let strings = b"\0targetSuffix\0target\0local\0missing\0zero\0";
        for (index, kind, bytes, link, entry_size, name) in [
            (1, 3, strings.to_vec(), 0, 0, 0),
            (
                2,
                SHT_DYNSYM,
                symbol_table(&[(1, 0x110, 1), (14, 0x220, 1), (27, 0x330, 0), (35, 0, 1)]),
                1,
                size_of::<Sym>(),
                0,
            ),
            (3, 3, strings.to_vec(), 0, 0, 0),
            (
                4,
                SHT_SYMTAB,
                symbol_table(&[(21, 0x440, 1)]),
                3,
                size_of::<Sym>(),
                0,
            ),
            (5, 3, b"\0.gnu_debugdata\0".to_vec(), 0, 0, 0),
            (6, 1, debug_data.to_vec(), 0, 0, 1),
        ] {
            let start = data.len();
            data.extend_from_slice(&bytes);
            let section = sections + index * size_of::<Shdr>();
            put(
                &mut data,
                section + offset_of!(Shdr, sh_type),
                kind.to_ne_bytes(),
            );
            put(
                &mut data,
                section + offset_of!(Shdr, sh_name),
                (name as u32).to_ne_bytes(),
            );
            put(
                &mut data,
                section + offset_of!(Shdr, sh_offset),
                (start as elf_types::Off).to_ne_bytes(),
            );
            put(
                &mut data,
                section + offset_of!(Shdr, sh_size),
                (bytes.len() as elf_types::Xword).to_ne_bytes(),
            );
            put(
                &mut data,
                section + offset_of!(Shdr, sh_link),
                (link as u32).to_ne_bytes(),
            );
            put(
                &mut data,
                section + offset_of!(Shdr, sh_entsize),
                (entry_size as elf_types::Xword).to_ne_bytes(),
            );
        }
        data
    }

    fn symbol_table(entries: &[(u32, usize, u16)]) -> Vec<u8> {
        let mut data = vec![0; entries.len() * size_of::<Sym>()];
        for (index, &(name, value, section)) in entries.iter().enumerate() {
            let offset = index * size_of::<Sym>();
            put(
                &mut data,
                offset + offset_of!(Sym, st_name),
                name.to_ne_bytes(),
            );
            put(
                &mut data,
                offset + offset_of!(Sym, st_value),
                (value as elf_types::Addr).to_ne_bytes(),
            );
            put(
                &mut data,
                offset + offset_of!(Sym, st_shndx),
                section.to_ne_bytes(),
            );
        }
        data
    }

    #[test]
    fn distinguishes_exact_overloaded_local_and_undefined_symbols() {
        let data = fixture(&[]);
        let elf = IndexedElf::from_backing(ElfBacking::Owned(data)).unwrap();
        assert_eq!(elf.find(b"target", false), Some((0x220, false)));
        assert_eq!(elf.find(b"target", true), Some((0x110, false)));
        assert_eq!(elf.find(b"local", false), Some((0x440, false)));
        assert!(elf.find(b"missing", false).is_none());
        assert!(elf.find(b"zero", false).is_none());
        assert!(elf.find(b"targ", false).is_none());
    }

    #[test]
    fn rejects_invalid_headers_and_symbol_table_boundaries() {
        let original = fixture(&[]);
        for length in 0..size_of::<Ehdr>() {
            assert!(
                IndexedElf::from_backing(ElfBacking::Owned(original[..length].to_vec())).is_none()
            );
        }
        let mut data = original.clone();
        data[5] ^= 3;
        assert!(IndexedElf::from_backing(ElfBacking::Owned(data)).is_none());
        let mut data = original.clone();
        put(
            &mut data,
            offset_of!(Ehdr, e_shoff),
            elf_types::Off::MAX.to_ne_bytes(),
        );
        assert!(IndexedElf::from_backing(ElfBacking::Owned(data)).is_none());
        let dynsym = size_of::<Ehdr>() + 1 + 2 * size_of::<Shdr>();
        for (offset, value) in [
            (offset_of!(Shdr, sh_offset), elf_types::Xword::MAX),
            (offset_of!(Shdr, sh_size), elf_types::Xword::MAX),
            (offset_of!(Shdr, sh_entsize), 0),
        ] {
            let mut data = original.clone();
            put(&mut data, dynsym + offset, value.to_ne_bytes());
            let elf = IndexedElf::from_backing(ElfBacking::Owned(data)).unwrap();
            assert!(elf.find(b"target", false).is_none());
            assert_eq!(elf.find(b"local", false), Some((0x440, false)));
        }
        let mut data = original;
        put(
            &mut data,
            dynsym + offset_of!(Shdr, sh_link),
            u32::MAX.to_ne_bytes(),
        );
        assert!(
            IndexedElf::from_backing(ElfBacking::Owned(data))
                .unwrap()
                .find(b"target", false)
                .is_none()
        );
    }

    #[test]
    fn bounds_string_reads_to_their_own_section() {
        let mut data = fixture(&[]);
        let dynstr = size_of::<Ehdr>() + 1 + size_of::<Shdr>();
        let offset = ElfFile::from_slice(&data)
            .unwrap()
            .shdr(1)
            .unwrap()
            .sh_offset as usize;
        data[offset + 20] = b'X';
        put(
            &mut data,
            dynstr + offset_of!(Shdr, sh_size),
            (21 as elf_types::Xword).to_ne_bytes(),
        );
        let indexed = IndexedElf::from_backing(ElfBacking::Owned(data)).unwrap();
        assert!(indexed.find(b"target", false).is_none());
        assert_eq!(indexed.find(b"targetSuffix", false), Some((0x110, false)));
    }

    #[test]
    fn relocates_symbols_and_searches_cached_mini_elf() {
        let mut data = fixture(&[]);
        let symtab = size_of::<Ehdr>() + 1 + 4 * size_of::<Shdr>();
        put(
            &mut data,
            symtab + offset_of!(Shdr, sh_type),
            0u32.to_ne_bytes(),
        );
        let resolver = ArtSymbolResolver {
            base: 0x10000,
            main: IndexedElf::from_backing(ElfBacking::Owned(data)).unwrap(),
            debug_data: OnceLock::from(Some(
                IndexedElf::from_backing(ElfBacking::Owned(fixture(&[]))).unwrap(),
            )),
        };
        assert_eq!(resolver.resolve("target", false), 0x10220);
        assert_eq!(resolver.resolve("target", true), 0x10110);
        assert_eq!(resolver.resolve("local", false), 0x10440);
        assert_eq!(resolver.resolve("loc", false), 0);
        assert_eq!(resolver.resolve("loc", true), 0x10440);
        assert_eq!(resolver.resolve("missing", false), 0);
    }

    #[test]
    fn parses_xz_footer_uncompressed_size_and_decompresses_high_ratio_stream() {
        const HIGH_RATIO_XZ: &[u8] = &[
            253, 55, 122, 88, 90, 0, 0, 1, 105, 34, 222, 54, 2, 0, 33, 1, 22, 0, 0, 0, 116, 47,
            229, 163, 224, 73, 111, 0, 104, 93, 0, 57, 153, 73, 219, 1, 163, 20, 94, 19, 173, 179,
            248, 53, 137, 39, 134, 165, 17, 180, 209, 144, 209, 95, 21, 235, 213, 13, 252, 32, 175,
            240, 133, 53, 148, 47, 13, 254, 12, 121, 96, 92, 14, 102, 12, 146, 128, 28, 203, 149,
            90, 210, 128, 121, 235, 153, 201, 250, 43, 224, 114, 9, 180, 208, 92, 67, 117, 51, 5,
            29, 255, 161, 252, 204, 9, 251, 178, 253, 132, 127, 52, 55, 181, 253, 94, 153, 139, 30,
            136, 245, 152, 221, 48, 113, 213, 61, 12, 195, 96, 22, 51, 190, 146, 7, 0, 0, 210, 46,
            179, 122, 0, 1, 128, 1, 240, 146, 1, 0, 205, 162, 111, 129, 62, 48, 13, 139, 2, 0, 0,
            0, 0, 1, 89, 90,
        ];
        let expected = b"selfhook-symbol-table-payload-0123456789abcdef\n".repeat(400);
        assert_eq!(
            xz_uncompressed_size(HIGH_RATIO_XZ, 64 * 1024 * 1024),
            Some(expected.len())
        );
        assert_eq!(xz_uncompressed_size(HIGH_RATIO_XZ, 1024), None);

        let mut corrupted = HIGH_RATIO_XZ.to_vec();
        let corrupt_idx = corrupted.len() - 3;
        corrupted[corrupt_idx] ^= 1;
        assert_eq!(xz_uncompressed_size(&corrupted, 64 * 1024 * 1024), None);

        let decoded = decompress_xz(HIGH_RATIO_XZ).unwrap();
        assert_eq!(decoded, expected);
    }

    #[cfg(unix)]
    #[test]
    fn mmap_file_backs_indexed_elf() {
        let data = fixture(&[]);
        let path =
            std::env::temp_dir().join(format!("selfhook-elf-test-{}.bin", std::process::id()));
        std::fs::write(&path, &data).unwrap();
        let backing = ElfBacking::mmap_file(path.to_str().unwrap()).unwrap();
        let _ = std::fs::remove_file(&path);
        let indexed = IndexedElf::from_backing(backing).unwrap();
        assert_eq!(indexed.find(b"target", false), Some((0x220, false)));
        assert_eq!(indexed.find(b"local", false), Some((0x440, false)));
    }
}

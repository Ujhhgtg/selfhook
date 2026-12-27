package dev.ujhhgtg.selfhook.internal;

import dev.ujhhgtg.selfhook.SelfHook.CtorInvoker;
import dev.ujhhgtg.selfhook.SelfHook.Invoker;
import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.InvocationTargetException;

/**
 * Vararg entry points for {@link Invoker}, written in Java so callers passing a null {@code
 * Object[]} array get reflection-compatible handling instead of Kotlin's null-parameter NPE.
 */
public interface InvokerEntry<T extends Invoker<T, U>, U extends Executable> extends Invoker<T, U> {

    Object[] NO_ARGS = new Object[0];

    @Override
    default Object invoke(Object thisObject, Object... args)
            throws InvocationTargetException, IllegalArgumentException, IllegalAccessException {
        return invokeWith(thisObject, args == null ? NO_ARGS : args);
    }

    @Override
    default Object invokeSpecial(Object thisObject, Object... args)
            throws InvocationTargetException, IllegalArgumentException, IllegalAccessException {
        return invokeSpecialWith(thisObject, args == null ? NO_ARGS : args);
    }

    Object invokeWith(Object thisObject, Object[] args)
            throws InvocationTargetException, IllegalArgumentException, IllegalAccessException;

    Object invokeSpecialWith(Object thisObject, Object[] args)
            throws InvocationTargetException, IllegalArgumentException, IllegalAccessException;

    interface Ctor<T> extends InvokerEntry<CtorInvoker<T>, Constructor<T>>, CtorInvoker<T> {

        @Override
        default T newInstance(Object... args)
                throws InvocationTargetException,
                        IllegalArgumentException,
                        IllegalAccessException,
                        InstantiationException {
            return newInstanceWith(args == null ? NO_ARGS : args);
        }

        @Override
        default <V> V newInstanceSpecial(Class<V> subClass, Object... args)
                throws InvocationTargetException,
                        IllegalArgumentException,
                        IllegalAccessException,
                        InstantiationException {
            return newInstanceSpecialWith(subClass, args == null ? NO_ARGS : args);
        }

        T newInstanceWith(Object[] args)
                throws InvocationTargetException,
                        IllegalArgumentException,
                        IllegalAccessException,
                        InstantiationException;

        <V> V newInstanceSpecialWith(Class<V> subClass, Object[] args)
                throws InvocationTargetException,
                        IllegalArgumentException,
                        IllegalAccessException,
                        InstantiationException;
    }
}

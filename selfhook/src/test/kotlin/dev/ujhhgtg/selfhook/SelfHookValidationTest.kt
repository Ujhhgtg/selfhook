package dev.ujhhgtg.selfhook

import dev.ujhhgtg.selfhook.internal.SelfHookBuilder
import java.lang.reflect.Constructor
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import org.junit.Assert.assertThrows
import org.junit.Test

class SelfHookValidationTest {
    private abstract class AbstractBase {
        abstract fun abstractMethod()
    }

    private class ConcreteTarget {
        fun normalMethod(): Int = 1
    }

    @Test
    fun rejectsAbstractAndForbiddenFrameworkMethods() {
        val abstractMethod = AbstractBase::class.java.getDeclaredMethod("abstractMethod")
        assertThrows(IllegalArgumentException::class.java) {
            SelfHookBuilder.validateHookTarget(abstractMethod)
        }

        val methodInvoke =
            Method::class
                .java
                .getDeclaredMethod(
                    "invoke",
                    Any::class.java,
                    Array<Any>::class.java,
                )
        assertThrows(IllegalArgumentException::class.java) {
            SelfHookBuilder.validateHookTarget(methodInvoke)
        }

        val ctorNewInstance =
            Constructor::class.java.getDeclaredMethod("newInstance", Array<Any>::class.java)
        assertThrows(IllegalArgumentException::class.java) {
            SelfHookBuilder.validateHookTarget(ctorNewInstance)
        }

        val objectGetClass = Any::class.java.getDeclaredMethod("getClass")
        assertThrows(IllegalArgumentException::class.java) {
            SelfHookBuilder.validateHookTarget(objectGetClass)
        }

        val selfHookInit = SelfHook::class.java.getDeclaredMethod("init")
        assertThrows(IllegalArgumentException::class.java) {
            SelfHookBuilder.validateHookTarget(selfHookInit)
        }

        val proxyClass =
            Proxy.getProxyClass(
                Runnable::class.java.classLoader,
                Runnable::class.java,
            )
        val proxyCtor = proxyClass.getDeclaredConstructors().first()
        assertThrows(IllegalArgumentException::class.java) {
            SelfHookBuilder.validateHookTarget(proxyCtor)
        }
    }

    @Test
    fun allowsNormalUserMethodsEvenInSamePackage() {
        val normal = ConcreteTarget::class.java.getDeclaredMethod("normalMethod")
        SelfHookBuilder.validateHookTarget(normal)
    }

    @Test
    fun callingHookBeforeInitThrowsIllegalStateException() {
        val normal = ConcreteTarget::class.java.getDeclaredMethod("normalMethod")
        assertThrows(IllegalStateException::class.java) { SelfHook.hook(normal) }
    }
}

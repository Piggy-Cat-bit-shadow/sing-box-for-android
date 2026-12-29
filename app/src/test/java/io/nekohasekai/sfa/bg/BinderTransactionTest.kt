package io.nekohasekai.sfa.bg

import android.os.IBinder
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class BinderTransactionTest {

    @Test
    fun synchronousReturnValueIsPreserved() {
        assertTrue(marshalBinderTransaction(0) { true })
        assertFalse(marshalBinderTransaction(0) { false })
    }

    @Test
    fun onewayTransactionBypassesExceptionMarshalling() {
        val failure = IOException("oneway failure stays local")

        val thrown = assertThrows(IOException::class.java) {
            marshalBinderTransaction(IBinder.FLAG_ONEWAY) { throw failure }
        }

        assertSame(failure, thrown)
        assertTrue(marshalBinderTransaction(IBinder.FLAG_ONEWAY) { true })
        assertFalse(marshalBinderTransaction(IBinder.FLAG_ONEWAY) { false })
    }

    @Test
    fun androidMarshallableExceptionsAreRethrownUnchanged() {
        val allowed = listOf(
            SecurityException("security"),
            IllegalArgumentException("argument"),
            NullPointerException("null"),
            IllegalStateException("state"),
            UnsupportedOperationException("unsupported"),
        )

        for (failure in allowed) {
            val thrown = assertThrows(failure.javaClass) {
                marshalBinderTransaction(0) { throw failure }
            }
            assertSame(failure, thrown)
        }
    }

    @Test
    fun genericSynchronousExceptionBecomesIllegalStateWithMessageAndCause() {
        val failure = IOException("socket lost")

        val thrown = assertThrows(IllegalStateException::class.java) {
            marshalBinderTransaction(0) { throw failure }
        }

        assertEquals("socket lost", thrown.message)
        assertSame(failure, thrown.cause)
    }

    @Test
    fun nullMessageFallsBackToExceptionToString() {
        val failure = object : Exception() {}

        val thrown = assertThrows(IllegalStateException::class.java) {
            marshalBinderTransaction(0) { throw failure }
        }

        assertEquals(failure.toString(), thrown.message)
        assertSame(failure, thrown.cause)
    }

    @Test
    fun errorsAreNotSwallowedOrWrapped() {
        val failure = AssertionError("fatal")

        val thrown = assertThrows(AssertionError::class.java) {
            marshalBinderTransaction(0) { throw failure }
        }

        assertSame(failure, thrown)
    }
}

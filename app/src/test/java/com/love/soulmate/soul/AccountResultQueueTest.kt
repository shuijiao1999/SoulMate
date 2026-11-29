package com.love.soulmate.soul

import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue

/** Guards the account-reader worker's nullable result transport. */
class AccountResultQueueTest {
    @Test
    fun `queue carries successful nullable result without inserting null`() {
        val queue = LinkedBlockingQueue<Result<List<SoulAccount>?>>()
        queue.put(Result.success(null))

        val result = queue.poll()
        assertTrue(result != null && result.isSuccess)
        assertNull(result?.getOrNull())
    }

    @Test
    fun `queue carries failure as a non-null envelope`() {
        val queue = LinkedBlockingQueue<Result<List<SoulAccount>?>>()
        queue.put(Result.failure(IllegalStateException("read failed")))

        val result = queue.poll()
        assertTrue(result != null && result.isFailure)
        assertTrue(result?.exceptionOrNull() is IllegalStateException)
    }
}

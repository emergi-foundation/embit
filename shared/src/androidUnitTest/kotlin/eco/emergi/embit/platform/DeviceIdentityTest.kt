package eco.emergi.embit.platform

import android.content.Context
import android.content.SharedPreferences
import io.mockk.every
import io.mockk.mockk
import java.util.Collections
import java.util.concurrent.CountDownLatch
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Minimal in-memory [SharedPreferences] so DeviceIdentity's persistence can be exercised without
 * Robolectric.
 */
private class FakeSharedPreferences : SharedPreferences {
    private val values = mutableMapOf<String, String?>()

    override fun getString(key: String?, defValue: String?): String? = values[key] ?: defValue

    override fun edit(): SharedPreferences.Editor = FakeEditor()

    override fun getAll(): MutableMap<String, *> = values.toMutableMap()
    override fun getInt(key: String?, defValue: Int) = defValue
    override fun getLong(key: String?, defValue: Long) = defValue
    override fun getFloat(key: String?, defValue: Float) = defValue
    override fun getBoolean(key: String?, defValue: Boolean) = defValue
    override fun getStringSet(key: String?, defValues: MutableSet<String>?) = defValues
    override fun contains(key: String?) = values.containsKey(key)
    override fun registerOnSharedPreferenceChangeListener(
        listener: SharedPreferences.OnSharedPreferenceChangeListener?
    ) = Unit

    override fun unregisterOnSharedPreferenceChangeListener(
        listener: SharedPreferences.OnSharedPreferenceChangeListener?
    ) = Unit

    private inner class FakeEditor : SharedPreferences.Editor {
        private val pending = mutableMapOf<String, String?>()

        override fun putString(key: String?, value: String?): SharedPreferences.Editor {
            pending[key!!] = value
            return this
        }

        override fun apply() {
            values.putAll(pending)
        }

        override fun commit(): Boolean {
            values.putAll(pending)
            return true
        }

        override fun putStringSet(key: String?, values: MutableSet<String>?) = this
        override fun putInt(key: String?, value: Int) = this
        override fun putLong(key: String?, value: Long) = this
        override fun putFloat(key: String?, value: Float) = this
        override fun putBoolean(key: String?, value: Boolean) = this
        override fun remove(key: String?) = this
        override fun clear() = this
    }
}

class DeviceIdentityTest {

    @Test
    fun `getOrCreateDeviceId persists and returns the same uuid across instances`() {
        val fakePrefs = FakeSharedPreferences()
        val context = mockk<Context> {
            every { getSharedPreferences(any(), any()) } returns fakePrefs
        }

        val first = DeviceIdentity(context).getOrCreateDeviceId()
        val second = DeviceIdentity(context).getOrCreateDeviceId()

        assertEquals(first, second)
    }

    @Test
    fun `concurrent getOrCreateDeviceId calls from separate instances converge on one id`() {
        val fakePrefs = FakeSharedPreferences()
        val context = mockk<Context> {
            every { getSharedPreferences(any(), any()) } returns fakePrefs
        }

        val threadCount = 16
        val startLatch = CountDownLatch(1)
        val doneLatch = CountDownLatch(threadCount)
        val results = Collections.synchronizedList(mutableListOf<String>())

        repeat(threadCount) {
            Thread {
                startLatch.await()
                results.add(DeviceIdentity(context).getOrCreateDeviceId())
                doneLatch.countDown()
            }.start()
        }
        startLatch.countDown()
        doneLatch.await()

        assertEquals(threadCount, results.size)
        assertEquals(1, results.toSet().size)
    }
}

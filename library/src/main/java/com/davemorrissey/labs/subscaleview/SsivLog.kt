package com.davemorrissey.labs.subscaleview

import android.util.Log

/**
 * Optional log hook of the library. Every line the library logs goes to [android.util.Log] as before and, when a
 * [sink] is set, to the sink as well (the host app can store it in its own log). While no sink is set the verbose
 * and debug helpers do nothing and build no strings.
 */
public object SsivLog {

	public fun interface Sink {
		/**
		 * [priority] is an [android.util.Log] constant. May be called from any thread. Must not throw and must not call
		 * back into the library (for example recycle()): it can run while the library holds a lock.
		 */
		public fun log(priority: Int, tag: String, message: String, throwable: Throwable?)
	}

	@Volatile
	public var sink: Sink? = null

	/** Lowest [android.util.Log] priority the sink receives; applies to every line sent to it, not only [v] / [d]. */
	@Volatile
	public var minPriority: Int = Log.VERBOSE

	public fun isLoggable(priority: Int): Boolean = sink != null && priority >= minPriority

	public inline fun v(tag: String, message: () -> String) {
		if (isLoggable(Log.VERBOSE)) emit(Log.VERBOSE, tag, message(), null)
	}

	public inline fun d(tag: String, message: () -> String) {
		if (isLoggable(Log.DEBUG)) emit(Log.DEBUG, tag, message(), null)
	}

	public fun d(tag: String, message: String, throwable: Throwable? = null) {
		if (throwable == null) Log.d(tag, message) else Log.d(tag, message, throwable)
		emit(Log.DEBUG, tag, message, throwable)
	}

	public fun w(tag: String, message: String, throwable: Throwable? = null) {
		if (throwable == null) Log.w(tag, message) else Log.w(tag, message, throwable)
		emit(Log.WARN, tag, message, throwable)
	}

	public fun e(tag: String, message: String, throwable: Throwable? = null) {
		if (throwable == null) Log.e(tag, message) else Log.e(tag, message, throwable)
		emit(Log.ERROR, tag, message, throwable)
	}

	@PublishedApi
	internal fun emit(priority: Int, tag: String, message: String, throwable: Throwable?) {
		val s = sink ?: return
		if (priority < minPriority) return
		try {
			s.log(priority, tag, message, throwable)
		} catch (_: Exception) {
			// a broken sink must never break image decoding
		}
	}
}

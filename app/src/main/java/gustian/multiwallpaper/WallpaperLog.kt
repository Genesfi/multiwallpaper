package gustian.multiwallpaper

import android.util.Log

/**
 * High-performance, zero-overhead conditional logging for MultiWallpaper.
 * In Release builds (BuildConfig.DEBUG == false), log formatting, string concatenation,
 * and lambda allocations are completely eliminated at runtime, preventing micro-stutters
 * during 60fps gesture swipes and continuous sensor loops.
 */
object WallpaperLog {

    const val TAG_DEBUG = "MW_DEBUG"
    const val TAG_SERVICE = "MultiWallpaper"

    inline fun d(tag: String = TAG_DEBUG, message: () -> String) {
        if (BuildConfig.DEBUG) {
            Log.d(tag, message())
        }
    }

    inline fun d(tag: String, message: String) {
        if (BuildConfig.DEBUG) {
            Log.d(tag, message)
        }
    }

    inline fun i(tag: String = TAG_DEBUG, message: () -> String) {
        if (BuildConfig.DEBUG) {
            Log.i(tag, message())
        }
    }

    inline fun i(tag: String, message: String) {
        if (BuildConfig.DEBUG) {
            Log.i(tag, message)
        }
    }

    inline fun w(tag: String = TAG_DEBUG, message: () -> String) {
        Log.w(tag, message())
    }

    inline fun w(tag: String, message: String) {
        Log.w(tag, message)
    }

    fun e(tag: String = TAG_DEBUG, message: String, throwable: Throwable? = null) {
        if (throwable != null) {
            Log.e(tag, message, throwable)
        } else {
            Log.e(tag, message)
        }
    }
}

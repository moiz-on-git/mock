package com.example.geohide.hook

import android.location.Location
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage

class LocationHook : IXposedHookLoadPackage {

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam?) {
        try {
            val pkg = lpparam?.packageName ?: return
            val cl = Location::class.java.classLoader
                ?: lpparam.classLoader
                ?: ClassLoader.getSystemClassLoader()

            synchronized(hookLock) {
                if (!hooksInstalled) {
                    installHooks(cl)
                    hooksInstalled = true
                }
                if (loggedPackages.add(pkg)) {
                    XposedBridge.log("$TAG hooked Location mock flags for package: $pkg")
                }
            }
        } catch (t: Throwable) {
            try {
                XposedBridge.log(t)
            } catch (_: Throwable) {
            }
        }
    }

    private fun installHooks(cl: ClassLoader) {
        try {
            XposedHelpers.findAndHookMethod(
                "android.location.Location",
                cl,
                "isFromMockProvider",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(p: MethodHookParam) {
                        try {
                            p.result = false
                        } catch (t: Throwable) {
                            XposedBridge.log(t)
                        }
                    }
                }
            )
        } catch (t: Throwable) {
            XposedBridge.log("$TAG failed to hook isFromMockProvider: ${t.message}")
            XposedBridge.log(t)
        }

        try {
            XposedHelpers.findAndHookMethod(
                "android.location.Location",
                cl,
                "isMock",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(p: MethodHookParam) {
                        try {
                            p.result = false
                        } catch (t: Throwable) {
                            XposedBridge.log(t)
                        }
                    }
                }
            )
        } catch (_: Throwable) {
            // Location.isMock() was introduced in API 31; ignore on Android 11 (API 30).
        }
    }

    companion object {
        private const val TAG = "[GeoHideFlagFix]"
        private val hookLock = Any()
        private var hooksInstalled = false
        private val loggedPackages = HashSet<String>()
    }
}

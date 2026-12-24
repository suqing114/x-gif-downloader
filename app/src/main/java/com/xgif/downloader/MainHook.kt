package com.xgif.downloader

import android.app.Application
import android.content.Context
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import java.lang.reflect.Field
import java.util.concurrent.atomic.AtomicBoolean

class MainHook : IXposedHookLoadPackage {

    companion object {
        private const val TAG = "XGifDownloader"
        private const val TARGET_PACKAGE = "com.twitter.android"
        private const val EXTRA_WAS_DOWNLOADABLE = "xgif_was_downloadable"
    }

    private val initialized = AtomicBoolean(false)

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName != TARGET_PACKAGE) return
        if (lpparam.processName != TARGET_PACKAGE) return

        val apkPath = lpparam.appInfo?.sourceDir ?: return
        val classLoader = lpparam.classLoader

        XposedHelpers.findAndHookMethod(
            Application::class.java,
            "onCreate",
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (!initialized.compareAndSet(false, true)) return
                    val app = param.thisObject as? Application ?: return
                    initHooks(app, apkPath, classLoader)
                }
            }
        )
    }

    private fun initHooks(app: Application, apkPath: String, classLoader: ClassLoader) {
        val cached = XTargetResolver.loadCached(app, apkPath)
        if (cached != null) {
            XposedBridge.log("$TAG: Loaded cached targets: $cached")
            if (installHooks(app, classLoader, cached)) {
                return
            }
            XposedBridge.log("$TAG: Cached targets failed to hook; clearing cache and re-resolving")
            XTargetResolver.clearCache(app)
        }

        Thread({
            val resolved = XTargetResolver.resolve(app, apkPath)
            if (resolved != null) {
                installHooks(app, classLoader, resolved)
            } else {
                XposedBridge.log("$TAG: Could not resolve X targets; hooks inactive")
            }
        }, "XGifDownloader-Init").apply {
            isDaemon = true
            start()
        }
    }

    private fun installHooks(
        app: Application,
        classLoader: ClassLoader,
        targets: XTargetResolver.Targets
    ): Boolean {
        try {
            val gifClass = classLoader.loadClass(targets.mediaContentGifClass)
            val variantClass = classLoader.loadClass(targets.mediaVariantClass)
            val downloadableField: Field = gifClass.getDeclaredField(targets.isDownloadableField).apply {
                isAccessible = true
            }

            // Hook 1: Full-screen media viewer top-right three-dot menu builder (com.x.media.a.q)
            // Temporarily treat MediaContentGif.isDownloadable as true so the native top-right
            // three-dot button and its "Save" menu item are shown for GIFs.
            val buildMenuClass = classLoader.loadClass(targets.buildMenuClass)
            val buildMenuParamClass = classLoader.loadClass(targets.buildMenuMediaParamClass)
            XposedHelpers.findAndHookMethod(
                buildMenuClass,
                targets.buildMenuMethod,
                Boolean::class.javaPrimitiveType,
                buildMenuParamClass,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val mediaObj = param.args.getOrNull(1) ?: return
                        if (!gifClass.isInstance(mediaObj)) return
                        try {
                            val wasDownloadable = downloadableField.getBoolean(mediaObj)
                            param.setObjectExtra(EXTRA_WAS_DOWNLOADABLE, wasDownloadable)
                            if (!wasDownloadable) {
                                downloadableField.setBoolean(mediaObj, true)
                            }
                        } catch (t: Throwable) {
                            XposedBridge.log("$TAG: Failed to flip isDownloadable: ${t.message}")
                        }
                    }

                    override fun afterHookedMethod(param: MethodHookParam) {
                        val mediaObj = param.args.getOrNull(1) ?: return
                        if (!gifClass.isInstance(mediaObj)) return
                        val wasDownloadable = param.getObjectExtra(EXTRA_WAS_DOWNLOADABLE) as? Boolean
                        if (wasDownloadable == false) {
                            runCatching { downloadableField.setBoolean(mediaObj, false) }
                        }
                    }
                }
            )

            // Hook 2: Full-screen media viewer save handler (com.x.media.p.b)
            // Intercept GIF saves before X's Premium check / MP4 downloader, and instead
            // download the MP4 variant and convert it into a real animated .gif saved to Gallery.
            val saveMediaClass = classLoader.loadClass(targets.saveMediaClass)
            val saveMediaParamClass = classLoader.loadClass(targets.saveMediaParamClass)
            val contextField: Field? = findContextField(saveMediaClass)

            XposedHelpers.findAndHookMethod(
                saveMediaClass,
                targets.saveMediaMethod,
                saveMediaParamClass,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val mediaObj = param.args.getOrNull(0) ?: return
                        if (!gifClass.isInstance(mediaObj)) return

                        // Cancel X's default save/upsell path for GIFs
                        param.result = null

                        val ctx = runCatching {
                            contextField?.get(param.thisObject) as? Context
                        }.getOrNull() ?: app

                        GifDownloadManager.downloadAndSaveAsGif(ctx, mediaObj, variantClass)
                    }
                }
            )

            XposedBridge.log(
                "$TAG: Hooks installed! menu=${targets.buildMenuClass}.${targets.buildMenuMethod}, " +
                    "save=${targets.saveMediaClass}.${targets.saveMediaMethod}"
            )
            return true
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: Failed to install hooks: ${t.message}")
            XposedBridge.log(t)
            return false
        }
    }

    private fun findContextField(clazz: Class<*>): Field? {
        var c: Class<*>? = clazz
        while (c != null && c != Any::class.java) {
            for (f in c.declaredFields) {
                if (Context::class.java.isAssignableFrom(f.type)) {
                    f.isAccessible = true
                    return f
                }
            }
            c = c.superclass
        }
        return null
    }
}

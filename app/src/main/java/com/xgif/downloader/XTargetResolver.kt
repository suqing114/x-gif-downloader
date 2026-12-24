package com.xgif.downloader

import android.content.Context
import android.content.pm.PackageInfo
import android.os.Build
import de.robv.android.xposed.XposedBridge
import org.luckypray.dexkit.DexKitBridge
import java.io.File
import java.lang.reflect.Modifier

object XTargetResolver {
    private const val TAG = "XGifDownloader"
    private const val PREF_NAME = "x_gif_downloader_dexkit_cache_v2"

    data class Targets(
        val mediaContentGifClass: String,
        val mediaVariantClass: String,
        val isDownloadableField: String,
        val buildMenuClass: String,
        val buildMenuMethod: String,
        val buildMenuMediaParamClass: String,
        val saveMediaClass: String,
        val saveMediaMethod: String,
        val saveMediaParamClass: String
    )

    // Verified static fallbacks for known X builds (last resort if dynamic DEX resolution fails)
    private val KNOWN_FALLBACKS: Map<Long, Targets> = mapOf(
        // X 12.52.0-prod.01
        312520001L to Targets(
            mediaContentGifClass = "com.x.models.r4",
            mediaVariantClass = "com.x.models.media.d3",
            isDownloadableField = "g",
            buildMenuClass = "com.x.media.a",
            buildMenuMethod = "q",
            buildMenuMediaParamClass = "com.x.models.b5",
            saveMediaClass = "com.x.media.p",
            saveMediaMethod = "b",
            saveMediaParamClass = "com.x.models.b5"
        ),
        // X 12.53.0-prod.01
        312530001L to Targets(
            mediaContentGifClass = "com.x.models.s4",
            mediaVariantClass = "com.x.models.media.d3",
            isDownloadableField = "g",
            buildMenuClass = "com.x.media.e",
            buildMenuMethod = "t",
            buildMenuMediaParamClass = "com.x.models.d5",
            saveMediaClass = "com.x.media.v",
            saveMediaMethod = "c",
            saveMediaParamClass = "com.x.models.d5"
        )
    )

    fun loadCached(context: Context, apkPath: String): Targets? {
        val cacheKey = buildCacheKey(context, apkPath)
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        if (prefs.getString("cache_key", null) != cacheKey) return null

        val gifCls = prefs.getString("mediaContentGifClass", null) ?: return null
        val varCls = prefs.getString("mediaVariantClass", null) ?: return null
        val dlField = prefs.getString("isDownloadableField", null) ?: return null
        val menuCls = prefs.getString("buildMenuClass", null) ?: return null
        val menuMth = prefs.getString("buildMenuMethod", null) ?: return null
        val menuParam = prefs.getString("buildMenuMediaParamClass", null) ?: return null
        val saveCls = prefs.getString("saveMediaClass", null) ?: return null
        val saveMth = prefs.getString("saveMediaMethod", null) ?: return null
        val saveParam = prefs.getString("saveMediaParamClass", null) ?: return null

        return Targets(
            mediaContentGifClass = gifCls,
            mediaVariantClass = varCls,
            isDownloadableField = dlField,
            buildMenuClass = menuCls,
            buildMenuMethod = menuMth,
            buildMenuMediaParamClass = menuParam,
            saveMediaClass = saveCls,
            saveMediaMethod = saveMth,
            saveMediaParamClass = saveParam
        )
    }

    fun clearCache(context: Context) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit().clear().apply()
    }

    fun resolve(context: Context, apkPath: String): Targets? {
        // Tier 1: DexKit native C++ DEX search (fast, multi-threaded)
        resolveWithDexKit(context, apkPath)?.let {
            saveCache(context, apkPath, it)
            return it
        }

        // Tier 2: Pure-Kotlin DEX scanner (zero native .so dependency)
        XposedBridge.log("$TAG: Falling back to PureDexScanner for $apkPath")
        PureDexScanner.resolve(apkPath)?.let {
            saveCache(context, apkPath, it)
            return it
        }

        // Tier 3: Known verified version fallbacks
        return fallbackIfApplicable(context)
    }

    private fun resolveWithDexKit(context: Context, apkPath: String): Targets? {
        val startMs = System.currentTimeMillis()
        try {
            System.loadLibrary("dexkit")
            DexKitBridge.create(apkPath).use { bridge ->
                // 1. MediaContentGif (e.g. com.x.models.s4)
                val gifClassData = bridge.findClass {
                    matcher {
                        usingStrings("MediaContentGif(mediaId=")
                    }
                }.singleOrNull()
                if (gifClassData == null) {
                    XposedBridge.log("$TAG: DexKit failed to find MediaContentGif")
                    return null
                }

                // 2. MediaVariant (e.g. com.x.models.media.d3)
                val variantClassData = bridge.findClass {
                    matcher {
                        usingStrings("MediaVariant(url=")
                    }
                }.singleOrNull()
                if (variantClassData == null) {
                    XposedBridge.log("$TAG: DexKit failed to find MediaVariant")
                    return null
                }

                // 3. Single boolean field on MediaContentGif (isDownloadable)
                val downloadableField = gifClassData.fields.firstOrNull {
                    it.typeName == "boolean" && !Modifier.isStatic(it.modifiers)
                }
                if (downloadableField == null) {
                    XposedBridge.log("$TAG: DexKit failed to find isDownloadable boolean field on ${gifClassData.name}")
                    return null
                }

                // 4. Full-screen viewer overflow menu option enum (e.g. com.x.media.n1)
                val menuEnumData = bridge.findClass {
                    searchPackages("com.x.media")
                    matcher {
                        superClass("java.lang.Enum")
                        fields {
                            add { name = "Save" }
                            add { name = "LoadIn4k" }
                            add { name = "Speed" }
                            add { name = "Quality" }
                        }
                    }
                }.singleOrNull()
                if (menuEnumData == null) {
                    XposedBridge.log("$TAG: DexKit failed to find MediaMenuOption enum")
                    return null
                }

                // 5. Menu option list builder: static com.x.media.<cls>.<mth>(boolean, <MediaContent>) -> ImmutableList
                val buildMenuMethodData = bridge.findMethod {
                    searchPackages("com.x.media")
                    matcher {
                        modifiers = Modifier.STATIC
                        paramCount = 2
                        paramTypes("boolean", null)
                        usingFields {
                            add {
                                declaredClass = menuEnumData.name
                                name = "Save"
                            }
                            add {
                                declaredClass = gifClassData.name
                                name = downloadableField.name
                                type = "boolean"
                            }
                        }
                    }
                }.singleOrNull()
                if (buildMenuMethodData == null) {
                    XposedBridge.log("$TAG: DexKit failed to find buildMenuOptions method")
                    return null
                }

                // 6. Media viewer save handler: com.x.media.<cls>.<mth>(<MediaContent>) -> void
                val saveMediaMethodData = bridge.findMethod {
                    searchPackages("com.x.media")
                    matcher {
                        paramCount = 1
                        returnType = "void"
                        usingStrings("offline_videos_download_fallback")
                    }
                }.singleOrNull()
                if (saveMediaMethodData == null) {
                    XposedBridge.log("$TAG: DexKit failed to find saveMedia method")
                    return null
                }

                val targets = Targets(
                    mediaContentGifClass = gifClassData.name,
                    mediaVariantClass = variantClassData.name,
                    isDownloadableField = downloadableField.name,
                    buildMenuClass = buildMenuMethodData.declaredClassName,
                    buildMenuMethod = buildMenuMethodData.name,
                    buildMenuMediaParamClass = buildMenuMethodData.paramTypeNames[1],
                    saveMediaClass = saveMediaMethodData.declaredClassName,
                    saveMediaMethod = saveMediaMethodData.name,
                    saveMediaParamClass = saveMediaMethodData.paramTypeNames[0]
                )

                XposedBridge.log("$TAG: DexKit resolved targets in ${System.currentTimeMillis() - startMs}ms: $targets")
                return targets
            }
        } catch (t: Throwable) {
            XposedBridge.log("$TAG: DexKit threw exception: ${t.message}")
            XposedBridge.log(t)
            return null
        }
    }

    private fun fallbackIfApplicable(context: Context): Targets? {
        val verCode = getVersionCode(context)
        val fallback = KNOWN_FALLBACKS[verCode]
        return if (fallback != null) {
            XposedBridge.log("$TAG: Using verified fallback targets for versionCode=$verCode: $fallback")
            fallback
        } else {
            XposedBridge.log("$TAG: No fallback available for versionCode=$verCode")
            null
        }
    }

    private fun saveCache(context: Context, apkPath: String, targets: Targets) {
        val cacheKey = buildCacheKey(context, apkPath)
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit()
            .putString("cache_key", cacheKey)
            .putString("mediaContentGifClass", targets.mediaContentGifClass)
            .putString("mediaVariantClass", targets.mediaVariantClass)
            .putString("isDownloadableField", targets.isDownloadableField)
            .putString("buildMenuClass", targets.buildMenuClass)
            .putString("buildMenuMethod", targets.buildMenuMethod)
            .putString("buildMenuMediaParamClass", targets.buildMenuMediaParamClass)
            .putString("saveMediaClass", targets.saveMediaClass)
            .putString("saveMediaMethod", targets.saveMediaMethod)
            .putString("saveMediaParamClass", targets.saveMediaParamClass)
            .apply()
    }

    private fun buildCacheKey(context: Context, apkPath: String): String {
        val ver = getVersionCode(context)
        val mtime = runCatching { File(apkPath).lastModified() }.getOrDefault(0L)
        return "${ver}_$mtime"
    }

    private fun getVersionCode(context: Context): Long {
        return try {
            val pi: PackageInfo = context.packageManager.getPackageInfo(context.packageName, 0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pi.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                pi.versionCode.toLong()
            }
        } catch (_: Throwable) {
            -1L
        }
    }
}

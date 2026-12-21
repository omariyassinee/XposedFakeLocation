package com.noobexon.xposedfakelocation.xposed.hooks

import android.location.Location
import android.util.Log
import com.noobexon.xposedfakelocation.data.MANAGER_APP_PACKAGE_NAME
import com.noobexon.xposedfakelocation.data.model.LockedLocation
import com.noobexon.xposedfakelocation.xposed.utils.LocationUtil
import com.noobexon.xposedfakelocation.xposed.utils.PreferencesUtil
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Field
import java.lang.reflect.Method

/**
 * Per-client location hooks for microG (`com.google.android.gms`).
 *
 * Unlike generic [LocationApiHooks] (which hooks `Location#getLatitude()` without knowing which
 * client app requested the fix), microG's internal location manager carries a `ClientIdentity`
 * with the requesting app's `packageName`. Hooking microG's per-client delivery points lets
 * unscoped apps using Fused Location receive their own per-app locked coordinates or respect
 * `target_apps` / `spoof_all_apps` without injecting LSPosed into those apps.
 */
class MicroGLocationHooks(
    private val module: XposedInterface,
    private val classLoader: ClassLoader
) {
    private val tag = "[MicroGLocationHooks]"

    /**
     * Installs microG location hooks if microG's location classes are present in [classLoader].
     *
     * @return `true` if microG was detected and at least one delivery hook was installed; `false`
     *   otherwise (e.g. stock Google Play Services), allowing the caller to fall back to standard
     *   app-side hooks.
     */
    fun init(): Boolean {
        val holderClass = findClass(HOLDER_CLASS) ?: return false
        var hookedCount = 0
        hookedCount += hookRequestHolder(holderClass)
        hookedCount += hookLocationManagerGetLastLocation()
        hookedCount += hookLocationManagerInstanceGetLastLocation()

        if (hookedCount > 0) {
            module.log(Log.INFO, tag, "Instantiated microG per-client hooks successfully ($hookedCount hooks)")
            return true
        }
        return false
    }

    private fun hookRequestHolder(holderClass: Class<*>): Int {
        val methods = holderClass.declaredMethods.filter { it.name == "processNewLocation" }
        var hooked = 0
        methods.forEach { method ->
            runCatching {
                module.hook(method).intercept { chain ->
                    val original = chain.args.firstOrNull() as? Location ?: return@intercept chain.proceed()
                    val clientPkg = extractHolderPackageName(chain.thisObject)
                    val match = resolveTarget(clientPkg) ?: return@intercept chain.proceed()

                    val fake = LocationUtil.createFakeLocationForOverride(match.lockedLocation, original)
                    module.log(
                        Log.INFO,
                        tag,
                        "Replaced microG processNewLocation for ${match.packageName} (locked=${match.lockedLocation != null})."
                    )
                    chain.proceed(arrayOf<Any?>(fake))
                }
                hooked++
            }.onFailure {
                module.log(Log.ERROR, tag, "Failed hooking ${holderClass.name}#processNewLocation: ${it.message}")
            }
        }
        if (hooked > 0) {
            module.log(Log.INFO, tag, "Hooked ${holderClass.name}#processNewLocation ($hooked overloads).")
        }
        return hooked
    }

    private fun hookLocationManagerGetLastLocation(): Int {
        val managerClass = findClass(LOCATION_MANAGER_CLASS) ?: return 0
        val methods = managerClass.declaredMethods.filter { it.name == "getLastLocation" }
        var hooked = 0
        methods.forEach { method ->
            runCatching {
                module.hook(method).intercept { chain ->
                    val result = chain.proceed()
                    val original = result as? Location ?: return@intercept result
                    val clientPkg = extractClientIdentityPackageName(chain.args.firstOrNull())
                    val match = resolveTarget(clientPkg) ?: return@intercept result

                    val fake = LocationUtil.createFakeLocationForOverride(match.lockedLocation, original)
                    module.log(
                        Log.INFO,
                        tag,
                        "Replaced microG getLastLocation for ${match.packageName} (locked=${match.lockedLocation != null})."
                    )
                    fake
                }
                hooked++
            }.onFailure {
                module.log(Log.ERROR, tag, "Failed hooking ${managerClass.name}#getLastLocation: ${it.message}")
            }
        }
        if (hooked > 0) {
            module.log(Log.INFO, tag, "Hooked ${managerClass.name}#getLastLocation ($hooked overloads).")
        }
        return hooked
    }

    private fun hookLocationManagerInstanceGetLastLocation(): Int {
        val instanceClass = findClass(ABSTRACT_INSTANCE_CLASS) ?: return 0
        val methodNames = setOf("getLastLocation", "getLastLocationWith", "getLastLocationWithPackage")
        val methods = instanceClass.declaredMethods.filter { it.name in methodNames }
        var hooked = 0
        methods.forEach { method ->
            runCatching {
                module.hook(method).intercept { chain ->
                    val result = chain.proceed()
                    val original = result as? Location ?: return@intercept result
                    val clientPkg = (chain.args.firstOrNull() as? String)?.takeIf { it.isNotBlank() }
                        ?: extractFieldString(chain.thisObject, "packageName")
                    val match = resolveTarget(clientPkg) ?: return@intercept result

                    val fake = LocationUtil.createFakeLocationForOverride(match.lockedLocation, original)
                    module.log(
                        Log.INFO,
                        tag,
                        "Replaced microG ${method.name} for ${match.packageName} (locked=${match.lockedLocation != null})."
                    )
                    fake
                }
                hooked++
            }.onFailure {
                module.log(Log.ERROR, tag, "Failed hooking ${instanceClass.name}#${method.name}: ${it.message}")
            }
        }
        if (hooked > 0) {
            module.log(Log.INFO, tag, "Hooked ${instanceClass.name}#getLastLocation* ($hooked overloads).")
        }
        return hooked
    }

    private data class TargetMatch(
        val packageName: String,
        val lockedLocation: LockedLocation?
    )

    private fun resolveTarget(packageName: String?): TargetMatch? {
        if (packageName.isNullOrBlank() || packageName == MANAGER_APP_PACKAGE_NAME) return null
        val locked = PreferencesUtil.getLockedLocationForPackage(packageName)
        if (locked != null) return TargetMatch(packageName, locked)
        if (PreferencesUtil.getIsPlaying() != true) return null
        return if (
            SystemServicesHooks.shouldSpoofSystemPackage(
                packageName = packageName,
                targetApps = PreferencesUtil.getTargetApps(),
                spoofAllApps = PreferencesUtil.getSpoofAllApps()
            )
        ) {
            TargetMatch(packageName, null)
        } else {
            null
        }
    }

    private fun extractHolderPackageName(holder: Any?): String? {
        if (holder == null) return null
        val identity = runCatching {
            findMethod(holder.javaClass, "getClientIdentity")?.invoke(holder)
        }.getOrNull()
        return extractClientIdentityPackageName(identity)
    }

    private fun extractClientIdentityPackageName(identity: Any?): String? {
        if (identity == null) return null
        return extractFieldString(identity, "packageName")
            ?: runCatching { findMethod(identity.javaClass, "getPackageName")?.invoke(identity) as? String }.getOrNull()
    }

    private fun extractFieldString(target: Any?, fieldName: String): String? {
        if (target == null) return null
        return runCatching {
            findField(target.javaClass, fieldName)?.get(target) as? String
        }.getOrNull()
    }

    private fun findClass(name: String): Class<*>? = runCatching {
        Class.forName(name, false, classLoader)
    }.getOrNull()

    private fun findField(clazz: Class<*>, fieldName: String): Field? {
        var current: Class<*>? = clazz
        while (current != null) {
            try {
                return current.getDeclaredField(fieldName).apply { isAccessible = true }
            } catch (_: NoSuchFieldException) {
                current = current.superclass
            }
        }
        return null
    }

    private fun findMethod(clazz: Class<*>, methodName: String): Method? {
        var current: Class<*>? = clazz
        while (current != null) {
            try {
                return current.getDeclaredMethod(methodName).apply { isAccessible = true }
            } catch (_: NoSuchMethodException) {
                current = current.superclass
            }
        }
        return null
    }

    companion object {
        private const val HOLDER_CLASS =
            "org.microg.gms.location.manager.LocationRequestManager\$Companion\$LocationRequestHolder"
        private const val LOCATION_MANAGER_CLASS =
            "org.microg.gms.location.manager.LocationManager"
        private const val ABSTRACT_INSTANCE_CLASS =
            "org.microg.gms.location.manager.AbstractLocationManagerInstance"
    }
}

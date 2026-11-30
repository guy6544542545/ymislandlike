package com.example.yandexislandlike

import android.content.Context
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.os.Bundle
import android.os.RemoteCallbackList
import android.util.Log
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import java.lang.reflect.Modifier

class MainHook : IXposedHookLoadPackage {

    @Volatile private var optimisticFav: Boolean? = null
    @Volatile private var optimisticUntil: Long = 0L
    @Volatile private var loggedCallbackMethods = false

    private fun getYandexController(service: Any): MediaController? {
        val context = XposedHelpers.getObjectField(service, "a") as? Context ?: return null
        val msm = context.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
        return msm.getActiveSessions(null).firstOrNull { it.packageName == "ru.yandex.music" }
    }

    private fun invokeFavOnCallback(cb: Any, newIsFav: Boolean) {
        val methods = cb.javaClass.methods.filter {
            it.name.contains("fav", ignoreCase = true)
        }
        for (m in methods) {
            try {
                m.isAccessible = true
                val p = m.parameterTypes
                when {
                    p.isEmpty() -> m.invoke(cb)
                    p.size == 1 && (p[0] == Boolean::class.javaPrimitiveType || p[0] == Boolean::class.javaObjectType) ->
                        m.invoke(cb, newIsFav)
                    p.size == 2 && p[0] == String::class.java && (p[1] == Boolean::class.javaPrimitiveType || p[1] == Boolean::class.javaObjectType) ->
                        m.invoke(cb, "ru.yandex.music", newIsFav)
                    p.size == 2 && (p[0] == Boolean::class.javaPrimitiveType || p[0] == Boolean::class.javaObjectType) && p[1] == String::class.java ->
                        m.invoke(cb, newIsFav, "ru.yandex.music")
                    else -> continue
                }
                Log.i("YandexIslandLike", "Called ${cb.javaClass.simpleName}.${m.name}($newIsFav)")
                return
            } catch (e: Throwable) {
                Log.i("YandexIslandLike", "invoke ${m.name} err: $e")
            }
        }
    }

    private fun notifyRemoteCallbacks(service: Any, cl: ClassLoader, newIsFav: Boolean) {
        try {
            val islandIface = XposedHelpers.findClassIfExists("com.vivo.musicwidgetmix.remote.IIslandMusicCallback", cl)
            val keyguardIface = XposedHelpers.findClassIfExists("com.vivo.musicwidgetmix.remote.IKeyguardMusicCallback", cl)

            if (!loggedCallbackMethods && islandIface != null) {
                loggedCallbackMethods = true
                val sigs = islandIface.declaredMethods.joinToString { m ->
                    "${m.name}(${m.parameterTypes.joinToString(",") { it.simpleName }})"
                }
                Log.i("YandexIslandLike", "IIslandMusicCallback methods: $sigs")
            }

            var foundAny = false
            for (field in service.javaClass.declaredFields) {
                if (Modifier.isStatic(field.modifiers)) continue
                field.isAccessible = true
                val value = field.get(service) ?: continue

                when {
                    value is RemoteCallbackList<*> -> {
                        synchronized(value) {
                            val n = value.beginBroadcast()
                            try {
                                for (i in 0 until n) {
                                    val item = value.getBroadcastItem(i) ?: continue
                                    foundAny = true
                                    invokeFavOnCallback(item, newIsFav)
                                }
                            } finally {
                                value.finishBroadcast()
                            }
                        }
                    }
                    (islandIface != null && islandIface.isInstance(value)) ||
                    (keyguardIface != null && keyguardIface.isInstance(value)) -> {
                        foundAny = true
                        invokeFavOnCallback(value, newIsFav)
                    }
                    value is Collection<*> -> {
                        for (item in value) {
                            if (item != null && ((islandIface != null && islandIface.isInstance(item)) ||
                                (keyguardIface != null && keyguardIface.isInstance(item)))) {
                                foundAny = true
                                invokeFavOnCallback(item, newIsFav)
                            }
                        }
                    }
                    value is Map<*, *> -> {
                        for (item in value.values) {
                            if (item != null && ((islandIface != null && islandIface.isInstance(item)) ||
                                (keyguardIface != null && keyguardIface.isInstance(item)))) {
                                foundAny = true
                                invokeFavOnCallback(item, newIsFav)
                            }
                        }
                    }
                }
            }
            if (!foundAny) {
                val fieldList = service.javaClass.declaredFields.joinToString { "${it.name}:${it.type.simpleName}" }
                Log.i("YandexIslandLike", "No callbacks found in service. Fields: $fieldList")
            }
        } catch (e: Throwable) {
            Log.i("YandexIslandLike", "notifyRemoteCallbacks err: $e")
        }
    }

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName != "com.vivo.musicwidgetmix") return
        Log.i("YandexIslandLike", "module loaded")

        try {
            XposedHelpers.findAndHookMethod(
                "com.vivo.musicwidgetmix.service.MusicWidgetMixService" + "$" + "g",
                lpparam.classLoader,
                "execute",
                String::class.java,
                Bundle::class.java,
                object : XC_MethodHook() {

                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val action = param.args[0] as? String ?: return
                        if (action != "action_favorite") return

                        val service = XposedHelpers.getObjectField(param.thisObject, "a") ?: return
                        val currentPkg = XposedHelpers.getObjectField(service, "g") as? String
                        if (currentPkg != "ru.yandex.music") return

                        try {
                            val controller = getYandexController(service)
                            val likeAction = controller?.playbackState?.customActions?.firstOrNull {
                                it.action == "actionLike" || it.action == "actionUndoLike"
                            }

                            if (likeAction != null) {
                                val newIsFav = (likeAction.action == "actionLike")
                                optimisticFav = newIsFav
                                optimisticUntil = System.currentTimeMillis() + 1500L

                                controller.transportControls.sendCustomAction(likeAction, null)
                                Log.i("YandexIslandLike", "sent -> ${likeAction.action}")
                                notifyRemoteCallbacks(service, lpparam.classLoader, newIsFav)
                                param.result = Bundle().apply {
                                    putInt("returnCode", 0)
                                }
                            }
                        } catch (e: Throwable) {
                            Log.i("YandexIslandLike", "error: $e")
                        }
                    }

                    override fun afterHookedMethod(param: MethodHookParam) {
                        val action = param.args[0] as? String ?: return
                        val service = XposedHelpers.getObjectField(param.thisObject, "a") ?: return
                        val currentPkg = XposedHelpers.getObjectField(service, "g") as? String
                        if (currentPkg != "ru.yandex.music") return

                        val out = param.result as? Bundle ?: return

                        if (action == "get_support_event") {
                            val mask = out.getInt("returnData", 0)
                            out.putInt("returnData", mask or 0x3FF)
                        } else if (action == "get_is_favorite") {
                            val opt = optimisticFav
                            if (opt != null && System.currentTimeMillis() < optimisticUntil) {
                                out.putBoolean("returnData", opt)
                                return
                            }
                            try {
                                val controller = getYandexController(service)
                                val likeAction = controller?.playbackState?.customActions?.firstOrNull {
                                    it.action == "actionLike" || it.action == "actionUndoLike"
                                }
                                if (likeAction != null) {
                                    out.putBoolean("returnData", likeAction.action == "actionUndoLike")
                                }
                            } catch (e: Throwable) {
                                Log.i("YandexIslandLike", "get_is_favorite err: $e")
                            }
                        }
                    }
                }
            )
            Log.i("YandexIslandLike", "hook installed OK")
        } catch (e: Throwable) {
            Log.i("YandexIslandLike", "hook FAILED -> $e")
        }
    }
}

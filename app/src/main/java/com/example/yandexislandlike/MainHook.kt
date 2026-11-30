package com.example.yandexislandlike

import android.content.Context
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import java.lang.ref.WeakReference

class MainHook : IXposedHookLoadPackage {

    @Volatile private var islandWidgetRef: WeakReference<Any>? = null
    @Volatile private var optimisticFav: Boolean? = null
    @Volatile private var optimisticUntil: Long = 0L

    private fun getYandexController(service: Any): MediaController? {
        val context = XposedHelpers.getObjectField(service, "a") as? Context ?: return null
        val msm = context.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
        return msm.getActiveSessions(null).firstOrNull { it.packageName == "ru.yandex.music" }
    }

    private fun notifyIslandWidget(cl: ClassLoader, newIsFav: Boolean) {
        val widget = islandWidgetRef?.get()
        if (widget == null) {
            Log.i("YandexIslandLike", "IslandMusicWidget instance is null")
            return
        }

        Handler(Looper.getMainLooper()).post {
            try {
                val methods = widget.javaClass.declaredMethods.filter {
                    it.name.contains("Favorite", ignoreCase = true)
                }
                val sigs = methods.joinToString { m ->
                    "${m.name}(${m.parameterTypes.joinToString(",") { it.simpleName }})"
                }
                Log.i("YandexIslandLike", "Island fav methods: $sigs")

                val target = methods.firstOrNull { it.name == "onFavoriteStateChanged" } ?: methods.firstOrNull()
                if (target != null) {
                    target.isAccessible = true
                    val p = target.parameterTypes
                    when {
                        p.isEmpty() -> target.invoke(widget)
                        p.size == 1 && (p[0] == Boolean::class.javaPrimitiveType || p[0] == Boolean::class.javaObjectType) ->
                            target.invoke(widget, newIsFav)
                        p.size == 1 && p[0].name == "com.vivo.musicwidgetmix.event.FavoriteStateChangeEvent" -> {
                            val ev = p[0].getDeclaredConstructor().apply { isAccessible = true }.newInstance()
                            target.invoke(widget, ev)
                        }
                        else -> Log.i("YandexIslandLike", "Unsupported params for ${target.name}")
                    }
                    Log.i("YandexIslandLike", "Invoked ${target.name} on IslandMusicWidget")
                }
            } catch (e: Throwable) {
                Log.i("YandexIslandLike", "notifyIslandWidget err: $e")
            }
        }
    }

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName != "com.vivo.musicwidgetmix") return
        Log.i("YandexIslandLike", "module loaded")

        try {
            val islandClass = XposedHelpers.findClass(
                "com.vivo.musicwidgetmix.view.steep.island.IslandMusicWidget",
                lpparam.classLoader
            )
            XposedBridge.hookAllConstructors(islandClass, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    islandWidgetRef = WeakReference(param.thisObject)
                    Log.i("YandexIslandLike", "Captured IslandMusicWidget instance")
                }
            })
        } catch (e: Throwable) {
            Log.i("YandexIslandLike", "IslandMusicWidget hook err: $e")
        }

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
                                notifyIslandWidget(lpparam.classLoader, newIsFav)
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

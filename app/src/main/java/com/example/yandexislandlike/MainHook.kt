package com.example.yandexislandlike

import android.content.Context
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.os.Bundle
import android.util.Log
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage

class MainHook : IXposedHookLoadPackage {

    private fun getYandexController(service: Any): MediaController? {
        val context = XposedHelpers.getObjectField(service, "a") as? Context ?: return null
        val msm = context.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
        return msm.getActiveSessions(null).firstOrNull { it.packageName == "ru.yandex.music" }
    }

    private fun postFavoriteEvent(cl: ClassLoader, newIsFav: Boolean) {
        try {
            val eventClass = XposedHelpers.findClass("com.vivo.musicwidgetmix.event.FavoriteStateChangeEvent", cl)
            val ctors = eventClass.declaredConstructors.joinToString { c ->
                c.parameterTypes.joinToString(",", "(", ")") { it.simpleName }
            }
            Log.i("YandexIslandLike", "FavoriteStateChangeEvent ctors: $ctors")

            val event = eventClass.declaredConstructors.firstNotNullOfOrNull { ctor ->
                ctor.isAccessible = true
                val p = ctor.parameterTypes
                when {
                    p.size == 1 && (p[0] == Boolean::class.javaPrimitiveType || p[0] == Boolean::class.javaObjectType) ->
                        ctor.newInstance(newIsFav)
                    p.size == 2 && (p[0] == Boolean::class.javaPrimitiveType || p[0] == Boolean::class.javaObjectType) && p[1] == String::class.java ->
                        ctor.newInstance(newIsFav, "ru.yandex.music")
                    p.size == 2 && p[0] == String::class.java && (p[1] == Boolean::class.javaPrimitiveType || p[1] == Boolean::class.javaObjectType) ->
                        ctor.newInstance("ru.yandex.music", newIsFav)
                    else -> null
                }
            }

            if (event == null) {
                Log.i("YandexIslandLike", "Could not instantiate FavoriteStateChangeEvent")
                return
            }

            val busClass = XposedHelpers.findClassIfExists("org.greenrobot.eventbus.EventBus", cl)
                ?: XposedHelpers.findClassIfExists("org.greenrobot.eventbus.c", cl)
            if (busClass != null) {
                val getDefault = busClass.declaredMethods.firstOrNull {
                    it.parameterTypes.isEmpty() && it.returnType == busClass
                }
                val bus = getDefault?.invoke(null)
                val postMethod = busClass.declaredMethods.firstOrNull {
                    it.parameterTypes.size == 1 && it.parameterTypes[0] == Any::class.java && it.returnType == Void.TYPE
                }
                if (bus != null && postMethod != null) {
                    postMethod.isAccessible = true
                    postMethod.invoke(bus, event)
                    Log.i("YandexIslandLike", "Posted FavoriteStateChangeEvent($newIsFav) via ${busClass.name}")
                }
            } else {
                Log.i("YandexIslandLike", "EventBus class not found")
            }
        } catch (e: Throwable) {
            Log.i("YandexIslandLike", "postFavoriteEvent err: $e")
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
                                controller.transportControls.sendCustomAction(likeAction, null)
                                Log.i("YandexIslandLike", "sent -> ${likeAction.action}")
                                postFavoriteEvent(lpparam.classLoader, newIsFav)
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

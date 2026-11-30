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

    @Volatile private var optimisticFav: Boolean? = null
    @Volatile private var optimisticUntil: Long = 0L

    private fun getYandexController(service: Any): MediaController? {
        val context = XposedHelpers.getObjectField(service, "a") as? Context ?: return null
        val msm = context.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
        return msm.getActiveSessions(null).firstOrNull { it.packageName == "ru.yandex.music" }
    }

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName != "com.vivo.musicwidgetmix") return
        Log.i("YandexIslandLike", "module loaded")

        try {
            XposedHelpers.findAndHookMethod(
                "com.vivo.musicwidgetmix.h" + "$" + "a" + "$" + "a",
                lpparam.classLoader,
                "e",
                String::class.java,
                Bundle::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val ev = param.args[0] as? String
                        val b = param.args[1] as? Bundle
                        val keys = b?.keySet()?.joinToString { k -> "$k=${b.get(k)}" } ?: "null"
                        Log.i("YandexIslandLike", "CB.e -> event=$ev, bundle={$keys}")
                    }
                }
            )
            Log.i("YandexIslandLike", "CB.e hook installed OK")
        } catch (e: Throwable) {
            Log.i("YandexIslandLike", "CB.e hook FAILED -> $e")
        }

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
    }
}

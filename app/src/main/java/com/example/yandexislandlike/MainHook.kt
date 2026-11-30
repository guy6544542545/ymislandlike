package com.example.yandexislandlike

import android.content.Context
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.os.Bundle
import android.util.Log
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage

class MainHook : IXposedHookLoadPackage {

    private val ignoredActions = setOf(
        "get_position",
        "get_duration",
        "get_support_event",
        "get_is_favorite",
        "get_media_button_data"
    )

    private fun getYandexController(service: Any): MediaController? {
        val context = XposedHelpers.getObjectField(service, "a") as? Context ?: return null
        val msm = context.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
        return msm.getActiveSessions(null).firstOrNull { it.packageName == "ru.yandex.music" }
    }

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName != "com.vivo.musicwidgetmix") return
        Log.i("YandexIslandLike", "YandexIslandLike: module loaded")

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
                        val service = XposedHelpers.getObjectField(param.thisObject, "a") ?: return
                        val currentPkg = XposedHelpers.getObjectField(service, "g") as? String

                        if (action !in ignoredActions) {
                            Log.i("YandexIslandLike", "YandexIslandLike: CLICK/CMD -> action=$action, pkg=$currentPkg")
                        }

                        if (currentPkg != "ru.yandex.music") return
                        if (!action.contains("fav", ignoreCase = true) && !action.contains("like", ignoreCase = true)) return

                        try {
                            val controller = getYandexController(service)
                            val customActions = controller?.playbackState?.customActions
                            val names = customActions?.joinToString { "${it.action}:${it.name}" }
                            Log.i("YandexIslandLike", "YandexIslandLike: actions=[$names]")

                            val likeAction = customActions?.firstOrNull {
                                val name = it.name.toString()
                                val act = it.action.toString()
                                name.startsWith("Нравится", ignoreCase = true) ||
                                    name.startsWith("Like", ignoreCase = true) ||
                                    act.contains("like", ignoreCase = true)
                            }

                            if (likeAction != null) {
                                controller.transportControls.sendCustomAction(likeAction, null)
                                Log.i("YandexIslandLike", "YandexIslandLike: sent -> ${likeAction.name}")
                                param.result = Bundle().apply {
                                    putInt("returnCode", 0)
                                }
                            }
                        } catch (e: Throwable) {
                            Log.i("YandexIslandLike", "YandexIslandLike error: $e")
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
                            out.putInt("returnData", mask or 8)
                        } else if (action == "get_is_favorite") {
                            try {
                                val controller = getYandexController(service)
                                val likeAction = controller?.playbackState?.customActions?.firstOrNull {
                                    val name = it.name.toString()
                                    name.startsWith("Нравится", ignoreCase = true) ||
                                        name.startsWith("Like", ignoreCase = true)
                                }
                                if (likeAction != null) {
                                    val name = likeAction.name.toString()
                                    val isFav = name.contains("Выбрано", ignoreCase = true) ||
                                        name.contains("Убрать", ignoreCase = true) ||
                                        name.contains("Unlike", ignoreCase = true)
                                    out.putBoolean("returnData", isFav)
                                }
                            } catch (e: Throwable) {
                                Log.i("YandexIslandLike", "YandexIslandLike get_is_favorite err: $e")
                            }
                        }
                    }
                }
            )
            Log.i("YandexIslandLike", "YandexIslandLike: hook installed OK")
        } catch (e: Throwable) {
            Log.i("YandexIslandLike", "YandexIslandLike: hook FAILED -> $e")
        }
    }
}

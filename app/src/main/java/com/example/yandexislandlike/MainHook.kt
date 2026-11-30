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

    private val ignoredActions = setOf(
        "get_position",
        "get_duration",
        "get_support_event",
        "get_is_favorite",
        "get_media_button_data",
        "get_audio_level",
        "get_is_tencent_auth",
        "get_track_name",
        "get_artist_name",
        "get_loop_mode",
        "get_pkg_play_state",
        "action_data_collect",
        "action_request_whole_lrc"
    )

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
                            Log.i("YandexIslandLike", "CLICK/CMD -> action=$action, pkg=$currentPkg")
                        }

                        if (currentPkg != "ru.yandex.music") return
                        if (action.startsWith("get_")) return
                        if (!action.contains("fav", ignoreCase = true) && !action.contains("like", ignoreCase = true)) return

                        try {
                            val controller = getYandexController(service)
                            val likeAction = controller?.playbackState?.customActions?.firstOrNull {
                                it.action == "actionLike" || it.action == "actionUndoLike"
                            }

                            if (likeAction != null) {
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

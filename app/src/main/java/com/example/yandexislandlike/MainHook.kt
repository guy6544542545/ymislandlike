package com.example.yandexislandlike

import android.content.Context
import android.media.session.MediaSessionManager
import android.os.Bundle
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage

class MainHook : IXposedHookLoadPackage {

    private fun bundleToStr(b: Bundle?): String {
        if (b == null) return "null"
        return try {
            b.keySet().joinToString(", ", "{", "}") { key ->
                "$key=${b.get(key)}"
            }
        } catch (e: Throwable) {
            "err:$e"
        }
    }

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName != "com.vivo.musicwidgetmix") return
        XposedBridge.log("YandexIslandLike: module loaded in ${lpparam.packageName}")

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
                            val context = XposedHelpers.getObjectField(service, "a") as? Context ?: return
                            val msm = context.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
                            val controllers = msm.getActiveSessions(null)
                            val yandexController = controllers.firstOrNull { it.packageName == "ru.yandex.music" }
                            val customActions = yandexController?.playbackState?.customActions

                            val likeAction = customActions?.firstOrNull {
                                val name = it.name.toString()
                                name.startsWith("Нравится", ignoreCase = true) ||
                                    name.startsWith("Like", ignoreCase = true)
                            }

                            if (likeAction != null) {
                                yandexController.transportControls.sendCustomAction(likeAction, null)
                                XposedBridge.log("YandexIslandLike: sent like action -> ${likeAction.name}")
                                param.result = Bundle()
                            }
                        } catch (e: Throwable) {
                            XposedBridge.log("YandexIslandLike error: $e")
                        }
                    }

                    override fun afterHookedMethod(param: MethodHookParam) {
                        val action = param.args[0] as? String ?: return
                        if (action != "get_support_event" &&
                            action != "get_is_favorite" &&
                            action != "get_media_button_data"
                        ) return

                        val service = XposedHelpers.getObjectField(param.thisObject, "a") ?: return
                        val currentPkg = XposedHelpers.getObjectField(service, "g") as? String
                        if (currentPkg != "ru.yandex.music") return

                        val inBundle = bundleToStr(param.args[1] as? Bundle)
                        val outBundle = bundleToStr(param.result as? Bundle)
                        XposedBridge.log("YandexIslandLike: $action | in=$inBundle | out=$outBundle")
                    }
                }
            )
            XposedBridge.log("YandexIslandLike: hook installed OK")
        } catch (e: Throwable) {
            XposedBridge.log("YandexIslandLike: hook FAILED -> $e")
        }
    }
}

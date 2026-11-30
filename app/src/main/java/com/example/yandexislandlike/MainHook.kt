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

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName != "com.vivo.musicwidgetmix") return
        XposedBridge.log("YandexIslandLike: module loaded in ${lpparam.packageName}")

        try {
            XposedHelpers.findAndHookMethod(
                "com.vivo.musicwidgetmix.service.MusicWidgetMixService\$g",
                lpparam.classLoader,
                "execute",
                String::class.java,
                Bundle::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val action = param.args[0] as? String
                        val service = XposedHelpers.getObjectField(param.thisObject, "a")
                        val currentPkg = if (service != null) {
                            XposedHelpers.getObjectField(service, "g") as? String
                        } else null

                        XposedBridge.log("YandexIslandLike: execute() -> action=$action, pkg=$currentPkg")

                        if (action != "action_favorite") return
                        if (currentPkg != "ru.yandex.music") return

                        try {
                            val context = XposedHelpers.getObjectField(service, "a") as? Context ?: return
                            val msm = context.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
                            val controllers = msm.getActiveSessions(null)
                            val yandexController = controllers.firstOrNull { it.packageName == "ru.yandex.music" }
                            val customActions = yandexController?.playbackState?.customActions

                            XposedBridge.log("YandexIslandLike: controller=${yandexController != null}, actions=${customActions?.size}")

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
                }
            )
            XposedBridge.log("YandexIslandLike: hook installed OK")
        } catch (e: Throwable) {
            XposedBridge.log("YandexIslandLike: hook FAILED -> $e")
        }
    }
}

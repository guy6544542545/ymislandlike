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

        XposedHelpers.findAndHookMethod(
            "com.vivo.musicwidgetmix.service.MusicWidgetMixService\$g",
            lpparam.classLoader,
            "execute",
            String::class.java,
            Bundle::class.java,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val action = param.args[0] as? String ?: return
                    if (action != "action_favorite") return

                    try {
                        val service = XposedHelpers.getObjectField(param.thisObject, "a") ?: return
                        val currentPkg = XposedHelpers.getObjectField(service, "g") as? String
                        if (currentPkg != "ru.yandex.music") return

                        val context = XposedHelpers.getObjectField(service, "a") as? Context ?: return
                        val msm = context.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
                        val controllers = msm.getActiveSessions(null)

                        val yandexController = controllers.firstOrNull { it.packageName == "ru.yandex.music" }
                        val customActions = yandexController?.playbackState?.customActions ?: return

                        val likeAction = customActions.firstOrNull {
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
    }
}

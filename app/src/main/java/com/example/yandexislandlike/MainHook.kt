package com.example.yandexislandlike

import android.content.Context
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.RemoteCallbackList
import android.util.Log
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import java.lang.ref.WeakReference

class MainHook : IXposedHookLoadPackage {

    @Volatile private var lastServiceRef: WeakReference<Any>? = null
    @Volatile private var optimisticFav: Boolean? = null
    @Volatile private var optimisticUntil: Long = 0L
    @Volatile private var lastSyncedFav: Boolean? = null

    private fun getYandexController(service: Any): MediaController? {
        val context = XposedHelpers.getObjectField(service, "a") as? Context ?: return null
        val msm = context.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
        return msm.getActiveSessions(null).firstOrNull { it.packageName == "ru.yandex.music" }
    }

    private fun getCurrentYandexFav(service: Any): Boolean? {
        val opt = optimisticFav
        if (opt != null && System.currentTimeMillis() < optimisticUntil) {
            return opt
        }
        val controller = getYandexController(service) ?: return null
        val likeAction = controller.playbackState?.customActions?.firstOrNull {
            it.action == "actionLike" || it.action == "actionUndoLike"
        } ?: return null
        return likeAction.action == "actionUndoLike"
    }

    private fun broadcastFavoriteState(service: Any, newIsFav: Boolean) {
        Handler(Looper.getMainLooper()).post {
            try {
                val cbList = XposedHelpers.getObjectField(service, "x") as? RemoteCallbackList<*> ?: return@post
                synchronized(cbList) {
                    val count = cbList.beginBroadcast()
                    try {
                        for (i in 0 until count) {
                            val cb = cbList.getBroadcastItem(i) ?: continue
                            val bundle = Bundle().apply {
                                putBoolean("isFavorite", newIsFav)
                            }
                            XposedHelpers.callMethod(cb, "e", "EVENT_FAVORITE_STATE_CHANGED", bundle)
                        }
                        Log.i("YandexIslandLike", "Synced fav=$newIsFav to $count")
                    } finally {
                        cbList.finishBroadcast()
                    }
                }
            } catch (e: Throwable) {
                Log.i("YandexIslandLike", "broadcastFavoriteState err: $e")
            }
        }
    }

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName != "com.vivo.musicwidgetmix") return

        try {
            XposedHelpers.findAndHookMethod(
                "com.vivo.musicwidgetmix.h" + "$" + "a" + "$" + "a",
                lpparam.classLoader,
                "e",
                String::class.java,
                Bundle::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val ev = param.args[0] as? String ?: return
                        if (ev == "EVENT_FAVORITE_STATE_CHANGED") return

                        val b = param.args[1] as? Bundle ?: return
                        val service = lastServiceRef?.get() ?: return
                        val currentPkg = XposedHelpers.getObjectField(service, "g") as? String
                        if (currentPkg != "ru.yandex.music") return

                        val fav = getCurrentYandexFav(service) ?: return
                        if (b.containsKey("isFavorite")) {
                            b.putBoolean("isFavorite", fav)
                        }
                        if (lastSyncedFav != fav) {
                            lastSyncedFav = fav
                            broadcastFavoriteState(service, fav)
                        }
                    }
                }
            )
        } catch (e: Throwable) {
            Log.i("YandexIslandLike", "CB.e hook err: $e")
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
                    val service = XposedHelpers.getObjectField(param.thisObject, "a") ?: return
                    lastServiceRef = WeakReference(service)

                    if (action == "action_play_next" || action == "action_play_prev") {
                        optimisticFav = null
                        optimisticUntil = 0L
                        return
                    }

                    if (action != "action_favorite") return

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
                            lastSyncedFav = newIsFav

                            controller.transportControls.sendCustomAction(likeAction, null)
                            broadcastFavoriteState(service, newIsFav)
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
                    lastServiceRef = WeakReference(service)

                    val currentPkg = XposedHelpers.getObjectField(service, "g") as? String
                    if (currentPkg != "ru.yandex.music") return

                    val out = param.result as? Bundle ?: return

                    if (action == "get_support_event") {
                        val mask = out.getInt("returnData", 0)
                        out.putInt("returnData", mask or 0x3FF)
                    } else if (action == "get_is_favorite") {
                        try {
                            val fav = getCurrentYandexFav(service)
                            if (fav != null) {
                                out.putBoolean("returnData", fav)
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

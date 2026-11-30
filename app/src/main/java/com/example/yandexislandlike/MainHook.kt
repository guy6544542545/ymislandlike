package com.example.yandexislandlike

import android.content.Context
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.os.Bundle
import android.os.IInterface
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
    @Volatile private var dumped = false

    private fun getYandexController(service: Any): MediaController? {
        val context = XposedHelpers.getObjectField(service, "a") as? Context ?: return null
        val msm = context.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
        return msm.getActiveSessions(null).firstOrNull { it.packageName == "ru.yandex.music" }
    }

    private fun dumpServiceCallbacks(service: Any) {
        if (dumped) return
        dumped = true
        var cls: Class<*>? = service.javaClass
        while (cls != null && cls.name.startsWith("com.vivo")) {
            val fields = cls.declaredFields
                .filter { !Modifier.isStatic(it.modifiers) }
                .joinToString { "${it.name}:${it.type.simpleName}" }
            Log.i("YandexIslandLike", "Class ${cls.simpleName} fields: $fields")

            for (f in cls.declaredFields) {
                if (Modifier.isStatic(f.modifiers)) continue
                f.isAccessible = true
                val v = f.get(service) ?: continue
                if (v is RemoteCallbackList<*>) {
                    synchronized(v) {
                        val n = v.beginBroadcast()
                        try {
                            Log.i("YandexIslandLike", "RemoteCallbackList ${cls.simpleName}.${f.name} count=$n")
                            if (n > 0) {
                                val item = v.getBroadcastItem(0)
                                val methods = item.javaClass.interfaces.flatMap { it.declaredMethods.toList() }
                                    .joinToString { m -> "${m.name}(${m.parameterTypes.joinToString(",") { it.simpleName }})" }
                                Log.i("YandexIslandLike", "  item=${item.javaClass.name} methods: $methods")
                            }
                        } finally {
                            v.finishBroadcast()
                        }
                    }
                } else if (v is Collection<*> || v is Map<*, *>) {
                    val items = if (v is Collection<*>) v else (v as Map<*, *>).values
                    val first = items.firstOrNull { it is IInterface }
                    if (first != null) {
                        val methods = first.javaClass.interfaces.flatMap { it.declaredMethods.toList() }
                            .joinToString { m -> "${m.name}(${m.parameterTypes.joinToString(",") { it.simpleName }})" }
                        Log.i("YandexIslandLike", "Collection ${cls.simpleName}.${f.name} item=${first.javaClass.name} methods: $methods")
                    }
                }
            }
            cls = cls.superclass
        }
    }

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName != "com.vivo.musicwidgetmix") return
        Log.i("YandexIslandLike", "module loaded")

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
                            dumpServiceCallbacks(service)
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

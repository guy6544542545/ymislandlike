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
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

class MainHook : IXposedHookLoadPackage {

    private val tag = "YandexIslandLike"

    @Volatile private var lastServiceRef: WeakReference<Any>? = null
    @Volatile private var optimisticFav: Boolean? = null
    @Volatile private var optimisticUntil: Long = 0L
    @Volatile private var lastSyncedFav: Boolean? = null

    @Volatile private var outerServiceField: Field? = null
    @Volatile private var cbListField: Field? = null
    private val dispatchMethods = ConcurrentHashMap<Class<*>, Method>()
    private val hookedCbClasses = Collections.newSetFromMap(ConcurrentHashMap<Class<*>, Boolean>())
    private val isBroadcasting = AtomicBoolean(false)

    private fun getOuterService(innerObj: Any, serviceClass: Class<*>): Any? {
        var f = outerServiceField
        if (f == null) {
            f = innerObj.javaClass.declaredFields.firstOrNull {
                !Modifier.isStatic(it.modifiers) &&
                    it.type != Any::class.java &&
                    it.type.isAssignableFrom(serviceClass)
            }?.apply { isAccessible = true }
            outerServiceField = f
        }
        return f?.get(innerObj)
    }

    private fun getServiceContext(service: Any): Context? {
        if (service is Context) return service
        var cls: Class<*>? = service.javaClass
        while (cls != null && cls.name.startsWith("com.vivo")) {
            val f = cls.declaredFields.firstOrNull {
                !Modifier.isStatic(it.modifiers) && Context::class.java.isAssignableFrom(it.type)
            }
            if (f != null) {
                f.isAccessible = true
                return f.get(service) as? Context
            }
            cls = cls.superclass
        }
        return null
    }

    private fun isYandexActive(service: Any): Boolean {
        var cls: Class<*>? = service.javaClass
        while (cls != null && cls.name.startsWith("com.vivo")) {
            for (f in cls.declaredFields) {
                if (Modifier.isStatic(f.modifiers) || f.type != String::class.java) continue
                try {
                    f.isAccessible = true
                    if (f.get(service) == "ru.yandex.music") return true
                } catch (_: Throwable) {
                }
            }
            cls = cls.superclass
        }
        return false
    }

    private fun getYandexController(service: Any): MediaController? {
        val context = getServiceContext(service) ?: return null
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

    private fun getCallbackList(service: Any): RemoteCallbackList<*>? {
        var f = cbListField
        if (f == null) {
            var cls: Class<*>? = service.javaClass
            while (cls != null && cls.name.startsWith("com.vivo")) {
                val found = cls.declaredFields.firstOrNull {
                    !Modifier.isStatic(it.modifiers) && RemoteCallbackList::class.java.isAssignableFrom(it.type)
                }
                if (found != null) {
                    found.isAccessible = true
                    cbListField = found
                    f = found
                    break
                }
                cls = cls.superclass
            }
        }
        return f?.get(service) as? RemoteCallbackList<*>
    }

    private fun getDispatchMethod(cbClass: Class<*>): Method? {
        dispatchMethods[cbClass]?.let { return it }
        val m = cbClass.declaredMethods.firstOrNull {
            it.parameterTypes.size == 2 &&
                it.parameterTypes[0] == String::class.java &&
                it.parameterTypes[1] == Bundle::class.java
        } ?: cbClass.methods.firstOrNull {
            it.parameterTypes.size == 2 &&
                it.parameterTypes[0] == String::class.java &&
                it.parameterTypes[1] == Bundle::class.java
        }
        if (m != null) {
            m.isAccessible = true
            dispatchMethods[cbClass] = m
        }
        return m
    }

    private fun findExecuteMethod(serviceClass: Class<*>, cl: ClassLoader): Method? {
        val candidates = mutableListOf<Class<*>>()
        candidates.addAll(serviceClass.declaredClasses)
        for (c in 'a'..'z') {
            val cls = XposedHelpers.findClassIfExists("${serviceClass.name}\$$c", cl)
            if (cls != null && cls !in candidates) candidates.add(cls)
        }
        return candidates.firstNotNullOfOrNull { inner ->
            inner.declaredMethods.firstOrNull { m ->
                m.name == "execute" &&
                    m.parameterTypes.size == 2 &&
                    m.parameterTypes[0] == String::class.java &&
                    m.parameterTypes[1] == Bundle::class.java
            }
        }
    }

    private fun ensureCallbacksHooked(service: Any) {
        if (!isBroadcasting.compareAndSet(false, true)) return
        try {
            val cbList = getCallbackList(service) ?: return
            synchronized(cbList) {
                val count = cbList.beginBroadcast()
                try {
                    for (i in 0 until count) {
                        val cb = cbList.getBroadcastItem(i) ?: continue
                        val cls = cb.javaClass
                        if (!hookedCbClasses.add(cls)) continue
                        val method = getDispatchMethod(cls) ?: continue
                        XposedBridge.hookMethod(method, object : XC_MethodHook() {
                            override fun beforeHookedMethod(param: MethodHookParam) {
                                val ev = param.args[0] as? String ?: return
                                if (ev == "EVENT_FAVORITE_STATE_CHANGED") return

                                val svc = lastServiceRef?.get() ?: return
                                if (!isYandexActive(svc)) return

                                val fav = getCurrentYandexFav(svc) ?: return
                                val b = param.args[1] as? Bundle
                                if (b != null && b.containsKey("isFavorite")) {
                                    b.putBoolean("isFavorite", fav)
                                }
                                if (lastSyncedFav != fav) {
                                    lastSyncedFav = fav
                                    broadcastFavoriteState(svc, fav)
                                }
                            }
                        })
                    }
                } finally {
                    cbList.finishBroadcast()
                }
            }
        } catch (_: Throwable) {
        } finally {
            isBroadcasting.set(false)
        }
    }

    private fun broadcastFavoriteState(service: Any, newIsFav: Boolean) {
        Handler(Looper.getMainLooper()).post {
            if (!isBroadcasting.compareAndSet(false, true)) return@post
            try {
                val cbList = getCallbackList(service) ?: return@post
                synchronized(cbList) {
                    val count = cbList.beginBroadcast()
                    try {
                        for (i in 0 until count) {
                            val cb = cbList.getBroadcastItem(i) ?: continue
                            try {
                                val method = getDispatchMethod(cb.javaClass) ?: continue
                                val bundle = Bundle().apply {
                                    putBoolean("isFavorite", newIsFav)
                                }
                                method.invoke(cb, "EVENT_FAVORITE_STATE_CHANGED", bundle)
                            } catch (e: Throwable) {
                                Log.e(tag, "broadcast item err (${cb.javaClass.name})", e)
                            }
                        }
                    } finally {
                        cbList.finishBroadcast()
                    }
                }
            } catch (e: Throwable) {
                Log.e(tag, "broadcastFavoriteState err", e)
            } finally {
                isBroadcasting.set(false)
            }
        }
    }

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName != "com.vivo.musicwidgetmix") return

        try {
            val serviceClass = XposedHelpers.findClass(
                "com.vivo.musicwidgetmix.service.MusicWidgetMixService",
                lpparam.classLoader
            )

            val executeMethod = findExecuteMethod(serviceClass, lpparam.classLoader)
            if (executeMethod == null) {
                Log.w(tag, "execute(String, Bundle) not found")
                return
            }

            XposedBridge.hookMethod(executeMethod, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val action = param.args[0] as? String ?: return
                    val service = getOuterService(param.thisObject, serviceClass) ?: return
                    lastServiceRef = WeakReference(service)
                    ensureCallbacksHooked(service)

                    if (action == "action_play_next" || action == "action_play_prev") {
                        optimisticFav = null
                        optimisticUntil = 0L
                        return
                    }

                    if (action != "action_favorite") return
                    if (!isYandexActive(service)) return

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
                        Log.e(tag, "action_favorite err", e)
                    }
                }

                override fun afterHookedMethod(param: MethodHookParam) {
                    val action = param.args[0] as? String ?: return
                    val service = getOuterService(param.thisObject, serviceClass) ?: return
                    lastServiceRef = WeakReference(service)

                    if (!isYandexActive(service)) return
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
                            Log.e(tag, "get_is_favorite err", e)
                        }
                    }
                }
            })
        } catch (e: Throwable) {
            Log.e(tag, "init hook err", e)
        }
    }
}

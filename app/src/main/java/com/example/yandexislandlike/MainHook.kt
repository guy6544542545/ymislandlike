package com.example.yandexislandlike

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.RemoteCallbackList
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.widget.ProgressBar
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
import kotlin.math.PI
import kotlin.math.sin

class MainHook : IXposedHookLoadPackage {

    @Volatile private var lastServiceRef: WeakReference<Any>? = null
    @Volatile private var optimisticFav: Boolean? = null
    @Volatile private var optimisticUntil: Long = 0L
    @Volatile private var lastSyncedFav: Boolean? = null
    @Volatile private var isPlaying: Boolean = true

    @Volatile private var outerServiceField: Field? = null
    @Volatile private var cbListField: Field? = null
    private val dispatchMethods = ConcurrentHashMap<Class<*>, Method>()
    private val hookedCbClasses = Collections.newSetFromMap(ConcurrentHashMap<Class<*>, Boolean>())
    private val isBroadcasting = AtomicBoolean(false)
    private val seekBarLogged = AtomicBoolean(false)

    private val wavePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = Color.WHITE
    }
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = Color.argb(90, 255, 255, 255)
    }
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
    }
    private val wavePath = Path()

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
                                val b = param.args[1] as? Bundle ?: return
                                if (b.containsKey("playState")) {
                                    isPlaying = (b.getInt("playState", 0) == 3)
                                }
                                if (ev == "EVENT_FAVORITE_STATE_CHANGED") return

                                val svc = lastServiceRef?.get() ?: return
                                if (!isYandexActive(svc)) return

                                val fav = getCurrentYandexFav(svc) ?: return
                                if (b.containsKey("isFavorite")) {
                                    b.putBoolean("isFavorite", fav)
                                }
                                if (lastSyncedFav != fav) {
                                    lastSyncedFav = fav
                                    broadcastFavoriteState(svc, fav)
                                }
                            }
                        })
                        Log.i("YandexIslandLike", "Dynamic CB hook installed on ${cls.name}.${method.name}")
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
                                Log.i("YandexIslandLike", "broadcast item err (${cb.javaClass.name}): $e")
                            }
                        }
                    } finally {
                        cbList.finishBroadcast()
                    }
                }
            } catch (e: Throwable) {
                Log.i("YandexIslandLike", "broadcastFavoriteState err: $e")
            } finally {
                isBroadcasting.set(false)
            }
        }
    }

    private fun hookWavySeekBar(cl: ClassLoader) {
        try {
            val seekBarClass = XposedHelpers.findClassIfExists(
                "com.vivo.musicwidgetmix.view.MusicSeekBar",
                cl
            ) ?: return

            XposedHelpers.findAndHookMethod(
                seekBarClass,
                "onDraw",
                Canvas::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val view = param.thisObject as? View ?: return
                        val canvas = param.args[0] as? Canvas ?: return
                        if (view.width <= 0 || view.height <= 0) return

                        val progress: Float
                        val max: Float
                        if (view is ProgressBar) {
                            progress = view.progress.toFloat()
                            max = view.max.toFloat()
                        } else {
                            progress = try {
                                (XposedHelpers.callMethod(view, "getProgress") as? Number)?.toFloat() ?: 0f
                            } catch (_: Throwable) {
                                return
                            }
                            max = try {
                                (XposedHelpers.callMethod(view, "getMax") as? Number)?.toFloat() ?: 100f
                            } catch (_: Throwable) {
                                return
                            }
                        }
                        if (max <= 0f) return

                        if (seekBarLogged.compareAndSet(false, true)) {
                            Log.i("YandexIslandLike", "MusicSeekBar wavy onDraw active (${view.width}x${view.height})")
                        }

                        val density = view.resources.displayMetrics.density
                        val strokeWidth = 2.6f * density
                        wavePaint.strokeWidth = strokeWidth
                        trackPaint.strokeWidth = strokeWidth

                        val startX = view.paddingLeft.toFloat() + 6f * density
                        val endX = view.width - view.paddingRight.toFloat() - 6f * density
                        if (endX <= startX) return

                        val centerY = view.height / 2f
                        val fraction = (progress / max).coerceIn(0f, 1f)
                        val progressX = startX + (endX - startX) * fraction

                        if (progressX < endX) {
                            canvas.drawLine(progressX, centerY, endX, centerY, trackPaint)
                        }

                        if (progressX > startX) {
                            val waveLength = 22f * density
                            val baseAmp = if (isPlaying) 2.5f * density else 0f
                            val phase = if (isPlaying) {
                                (SystemClock.uptimeMillis() % 1100L) / 1100f * (2f * PI.toFloat())
                            } else {
                                0f
                            }
                            val step = 2f * density
                            val taperDist = 8f * density

                            wavePath.reset()
                            var x = startX
                            var first = true
                            while (x <= progressX) {
                                val distToEnd = progressX - x
                                val taper = if (distToEnd < taperDist) (distToEnd / taperDist) else 1f
                                val y = centerY + sin(((x - startX) / waveLength) * 2f * PI.toFloat() - phase) * baseAmp * taper
                                if (first) {
                                    wavePath.moveTo(x, y)
                                    first = false
                                } else {
                                    wavePath.lineTo(x, y)
                                }
                                x += step
                            }
                            wavePath.lineTo(progressX, centerY)
                            canvas.drawPath(wavePath, wavePaint)
                        }

                        val thumbW = 3.2f * density
                        val thumbH = 12f * density
                        canvas.drawRoundRect(
                            progressX - thumbW / 2f,
                            centerY - thumbH / 2f,
                            progressX + thumbW / 2f,
                            centerY + thumbH / 2f,
                            thumbW / 2f,
                            thumbW / 2f,
                            thumbPaint
                        )

                        if (isPlaying && view.isAttachedToWindow && view.windowVisibility == View.VISIBLE) {
                            view.postInvalidateOnAnimation()
                        }

                        param.result = null
                    }
                }
            )
            Log.i("YandexIslandLike", "Wavy MusicSeekBar hook installed")
        } catch (e: Throwable) {
            Log.i("YandexIslandLike", "Wavy SeekBar hook err: $e")
        }
    }

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName != "com.vivo.musicwidgetmix") return
        Log.i("YandexIslandLike", "module loaded")

        hookWavySeekBar(lpparam.classLoader)

        try {
            val serviceClass = XposedHelpers.findClass(
                "com.vivo.musicwidgetmix.service.MusicWidgetMixService",
                lpparam.classLoader
            )

            val executeMethod = findExecuteMethod(serviceClass, lpparam.classLoader)
            if (executeMethod == null) {
                Log.i("YandexIslandLike", "execute(String, Bundle) not found")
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
                        Log.i("YandexIslandLike", "action_favorite err: $e")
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
                            Log.i("YandexIslandLike", "get_is_favorite err: $e")
                        }
                    }
                }
            })
            Log.i("YandexIslandLike", "Universal hook installed on ${executeMethod.declaringClass.name}.execute")
        } catch (e: Throwable) {
            Log.i("YandexIslandLike", "init hook err: $e")
        }
    }
}

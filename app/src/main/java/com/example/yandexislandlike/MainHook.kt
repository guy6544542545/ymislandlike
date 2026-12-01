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
import android.view.View
import android.view.ViewGroup
import android.widget.AbsSeekBar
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
    private val loggedDrawClasses = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    private val isBroadcasting = AtomicBoolean(false)
    private val layoutLogged = AtomicBoolean(false)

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

    private fun log(msg: String) {
        XposedBridge.log("YandexIslandLike: $msg")
    }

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
                        log("Dynamic CB hook installed on ${cls.name}.${method.name}")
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
                                log("broadcast item err (${cb.javaClass.name}): $e")
                            }
                        }
                    } finally {
                        cbList.finishBroadcast()
                    }
                }
            } catch (e: Throwable) {
                log("broadcastFavoriteState err: $e")
            } finally {
                isBroadcasting.set(false)
            }
        }
    }

    private fun drawWavyProgress(view: View, canvas: Canvas): Boolean {
        val name = view.javaClass.name
        if (name.contains("Volume", ignoreCase = true) || name.contains("ButtonSize", ignoreCase = true)) {
            return false
        }
        if (view.width <= 0 || view.height <= 0) return false

        val progress: Float
        val max: Float
        if (view is ProgressBar) {
            progress = view.progress.toFloat()
            max = view.max.toFloat()
        } else {
            progress = try {
                (XposedHelpers.callMethod(view, "getProgress") as? Number)?.toFloat() ?: return false
            } catch (_: Throwable) {
                return false
            }
            max = try {
                (XposedHelpers.callMethod(view, "getMax") as? Number)?.toFloat() ?: return false
            } catch (_: Throwable) {
                return false
            }
        }
        if (max <= 0f) return false

        if (loggedDrawClasses.add(name)) {
            log("Wavy onDraw active on $name (${view.width}x${view.height}, $progress/$max)")
        }

        val density = view.resources.displayMetrics.density
        val strokeWidth = 2.6f * density
        wavePaint.strokeWidth = strokeWidth
        trackPaint.strokeWidth = strokeWidth

        val startX = view.paddingLeft.toFloat() + 6f * density
        val endX = view.width - view.paddingRight.toFloat() - 6f * density
        if (endX <= startX) return false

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
        return true
    }

    private fun hookWavySeekBar(cl: ClassLoader) {
        val drawHook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val view = param.thisObject as? View ?: return
                val canvas = param.args[0] as? Canvas ?: return
                if (drawWavyProgress(view, canvas)) {
                    param.result = null
                }
            }
        }

        try {
            XposedHelpers.findAndHookMethod(AbsSeekBar::class.java, "onDraw", Canvas::class.java, drawHook)
            log("Hooked AbsSeekBar.onDraw")
        } catch (e: Throwable) {
            log("AbsSeekBar.onDraw err: $e")
        }

        try {
            XposedHelpers.findAndHookMethod(
                ProgressBar::class.java,
                "onDraw",
                Canvas::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val view = param.thisObject as? View ?: return
                        if (view is AbsSeekBar) return
                        val canvas = param.args[0] as? Canvas ?: return
                        if (drawWavyProgress(view, canvas)) {
                            param.result = null
                        }
                    }
                }
            )
            log("Hooked ProgressBar.onDraw")
        } catch (e: Throwable) {
            log("ProgressBar.onDraw err: $e")
        }

        try {
            val musicSeekBar = XposedHelpers.findClassIfExists("com.vivo.musicwidgetmix.view.MusicSeekBar", cl)
            if (musicSeekBar != null) {
                val declaredOnDraw = musicSeekBar.declaredMethods.firstOrNull {
                    it.name == "onDraw" && it.parameterTypes.size == 1 && it.parameterTypes[0] == Canvas::class.java
                }
                if (declaredOnDraw != null) {
                    XposedBridge.hookMethod(declaredOnDraw, drawHook)
                    log("Hooked MusicSeekBar.onDraw directly (super=${musicSeekBar.superclass?.name})")
                } else {
                    log("MusicSeekBar has no declared onDraw (super=${musicSeekBar.superclass?.name})")
                }
            }
        } catch (e: Throwable) {
            log("MusicSeekBar hook err: $e")
        }

        try {
            val seekBarLayout = XposedHelpers.findClassIfExists("com.vivo.musicwidgetmix.view.SeekBarLayout", cl)
            if (seekBarLayout != null) {
                XposedHelpers.findAndHookMethod(
                    ViewGroup::class.java,
                    "dispatchDraw",
                    Canvas::class.java,
                    object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            val vg = param.thisObject as? ViewGroup ?: return
                            if (!seekBarLayout.isInstance(vg)) return
                            if (layoutLogged.compareAndSet(false, true)) {
                                val children = (0 until vg.childCount).map {
                                    val c = vg.getChildAt(it)
                                    "${c.javaClass.name}(${c.width}x${c.height})"
                                }.joinToString(", ")
                                log("SeekBarLayout drawn (${vg.width}x${vg.height}), children=[$children]")
                            }
                        }
                    }
                )
                log("Hooked SeekBarLayout diagnostic dispatchDraw")
            }
        } catch (e: Throwable) {
            log("SeekBarLayout hook err: $e")
        }
    }

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName != "com.vivo.musicwidgetmix") return
        log("module loaded")

        hookWavySeekBar(lpparam.classLoader)

        try {
            val serviceClass = XposedHelpers.findClass(
                "com.vivo.musicwidgetmix.service.MusicWidgetMixService",
                lpparam.classLoader
            )

            val executeMethod = findExecuteMethod(serviceClass, lpparam.classLoader)
            if (executeMethod == null) {
                log("execute(String, Bundle) not found")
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
                        log("action_favorite err: $e")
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
                            log("get_is_favorite err: $e")
                        }
                    }
                }
            })
            log("Universal hook installed on ${executeMethod.declaringClass.name}.execute")
        } catch (e: Throwable) {
            log("init hook err: $e")
        }
    }
}

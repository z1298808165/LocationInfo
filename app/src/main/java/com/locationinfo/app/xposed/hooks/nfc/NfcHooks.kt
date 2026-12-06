package com.locationinfo.app.xposed.hooks.nfc

import android.app.Activity
import android.content.Context
import android.nfc.NdefMessage
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.nfc.tech.Ndef
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import com.locationinfo.app.core.model.NfcTagSpec
import com.locationinfo.app.core.model.SimFeature
import com.locationinfo.app.core.nfc.NfcFactory
import com.locationinfo.app.xposed.HookContext
import com.locationinfo.app.xposed.ModuleState
import com.locationinfo.app.xposed.util.Reflect
import com.locationinfo.app.xposed.util.XLog
import io.github.libxposed.api.XposedInterface
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.IdentityHashMap
import java.util.WeakHashMap

/**
 * NFC 模拟 Hook。
 *
 * 目标 App 使用 NFC 主要有两条路径：
 * 1. **Reader Mode**（`enableReaderMode` + `ReaderCallback.onTagDiscovered`）——完全在应用进程内， 系统只是把 Tag
 *    交给回调。这条路径可以 100% 伪造：我们让 App 以为注册成功，然后自己按模板 周期性地调用它自己的回调，把 `NfcFactory.buildTag()` 造出来的 Tag
 *    递进去。
 * 2. **前台调度 / NDEF 发现**（`enableForegroundDispatch` + `onNewIntent(ACTION_NDEF_DISCOVERED)`）
 *    ——需要一个真实 Intent 由系统 ActivityManager 分发，模块侧无法凭空产生，只能保证 `Tag` / `Ndef` 的读取接口对「我们造出来的
 *    Tag」返回模板值。这条路径是**已知限制**。
 *
 * 因此实现重心是 Reader Mode 注入，另外给 Tag / Ndef / BasicTagTechnology 的读取做兜底， 让 App 拿到手以后无论怎么读（getId /
 * getTechList / Ndef.get / getNdefMessage / getMaxSize …） 都能看到模板数据。
 *
 * 所有 Hook 第一行判断生效条件：`config.nfc.enabled && isPlaying() && isTargetProcess()`，
 * 任何异常都在本地吞掉并写日志，绝不影响目标进程。
 */
object NfcHooks {

  private const val TAG = "NFC"

  /** 注册 reader mode 后延迟首投，模拟真实「贴卡」时序。 */
  private const val FIRST_DELAY_MS = 500L
  private const val MIN_INTERVAL_MS = 300L
  private const val MAX_INTERVAL_MS = 60_000L
  private const val DEFAULT_INTERVAL_MS = 3000L

  /** 待激活回调 / 合成对象注册表的容量上限，防止长期运行无限增长。 */
  private const val PENDING_LIMIT = 16
  private const val REGISTRY_LIMIT = 64

  private const val ADAPTER_CLASS = "android.nfc.NfcAdapter"
  private const val TAG_CLASS = "android.nfc.Tag"
  private const val NDEF_CLASS = "android.nfc.tech.Ndef"
  private const val BASIC_TECH_CLASS = "android.nfc.tech.BasicTagTechnology"

  // ---------------------------------------------------------------- state

  /** 回放循环跑在独立线程：真实 ReaderCallback 也来自 binder 线程，不是主线程。 */
  private val loopHandler: Handler by lazy { createLoopHandler() }

  /** activity → 当前 reader mode 回放会话。 */
  private val sessions: MutableMap<Activity, ReaderSession> =
      Collections.synchronizedMap(WeakHashMap<Activity, ReaderSession>())

  /** activity → 在模拟未生效时注册过来的回调，等模拟开始时补启动。 */
  private val pending: MutableMap<Activity, WeakReference<Any>> =
      Collections.synchronizedMap(WeakHashMap<Activity, WeakReference<Any>>())

  /** 合成 Tag / Ndef → 生成它的模板。用 identity 语义，避免和系统真实对象混淆。 */
  private val tagRegistry = SpecRegistry()
  private val ndefRegistry = SpecRegistry()

  /** 最近一次构造的 Tag / Ndef，复用实例：App 里做身份比较时不会来回变化。 */
  private var cachedTagSpec: NfcTagSpec? = null
  private var cachedTag: Tag? = null
  private var cachedNdefTag: Tag? = null
  private var cachedNdef: Ndef? = null

  /** 反射兜底期间置位，让 hook 直接走真实逻辑，避免自我递归。 */
  private val bypass = ThreadLocal<Boolean>()

  // ---------------------------------------------------------------- install

  fun install(ctx: HookContext) {
    try {
      // 合成 Tag 依赖 @hide 构造器 / @hide static 方法，先尝试隐藏 API 豁免
      ctx.ensureHiddenApi()
    } catch (t: Throwable) {
      ctx.warn("hidden api 豁免失败，继续尝试", t)
    }

    installSafely(ctx, "adapter") { installAdapterHooks(ctx) }
    installSafely(ctx, "readerMode") { installReaderModeHooks(ctx) }
    installSafely(ctx, "tag") { installTagHooks(ctx) }
    installSafely(ctx, "ndef") { installNdefHooks(ctx) }
    installSafely(ctx, "tagTechnology") { installTagTechnologyHooks(ctx) }

    ctx.log("NFC hooks installed（reader mode 注入 + Tag/Ndef 兜底）")
  }

  /** 单个 Hook 组的失败不能拖累其它组，也不能冒泡到目标进程。 */
  private inline fun installSafely(ctx: HookContext, name: String, block: () -> Unit) {
    try {
      block()
    } catch (t: Throwable) {
      ctx.warn("NFC hook 组 '$name' 安装失败（已跳过）", t)
    }
  }

  // ---------------------------------------------------------------- NfcAdapter

  /** `isEnabled()` → true；`getDefaultAdapter(Context)` 为 null 时尝试取真实 adapter。 */
  private fun installAdapterHooks(ctx: HookContext) {
    if (ctx.clazz(ADAPTER_CLASS) == null) {
      // 极少见的裁剪 ROM，静默跳过
      ctx.debug("NfcAdapter 不存在，跳过 NFC Hook")
      return
    }

    ctx.hookByName(ADAPTER_CLASS, "isEnabled", "nfc.isEnabled") { chain ->
      if (!active()) {
        chain.proceed()
      } else {
        // App 通常在 onResume 里先问 isEnabled，再 enableReaderMode；
        // 之前因「模拟未开启」被跳过的注册在这里补启动。
        try {
          kickPendingSessions(ctx)
        } catch (t: Throwable) {
          ctx.warn("补启动 reader mode 失败", t)
        }
        true
      }
    }

    ctx.hookByName(ADAPTER_CLASS, "getDefaultAdapter", "nfc.getDefaultAdapter") { chain ->
      if (!active()) {
        chain.proceed()
      } else {
        val original =
            try {
              chain.proceed()
            } catch (t: Throwable) {
              ctx.debug("getDefaultAdapter 原逻辑异常：${t.javaClass.simpleName}")
              null
            }
        if (original != null) {
          original
        } else {
          // NfcAdapter 没有公开构造器，只能从系统里捞一个真实实例；捞不到就放弃（返回 null）
          fallbackAdapter(ctx, chain)
        }
      }
    }
  }

  /**
   * 取一个真实 NfcAdapter 实例。NfcAdapter 的构造器是 @hide 的且持有系统服务， 直接 new 出来不可用，所以这里只做「找现成的」：静态单例 / 无参
   * getDefaultAdapter / NfcManager。
   */
  private fun fallbackAdapter(ctx: HookContext, chain: XposedInterface.Chain): Any? {
    val context =
        try {
          chain.getArg(0) as? Context
        } catch (_: Throwable) {
          null
        }
    if (context == null) return null
    try {
      bypass.set(true)
      // 1) 静态字段里的单例（不同 ROM 名字不同，逐个尝试）
      for (fieldName in arrayOf("sSingleton", "sNfcAdapterSingleton", "mSingleton")) {
        val field = Reflect.field(NfcAdapter::class.java, fieldName) ?: continue
        val value =
            try {
              field.get(null)
            } catch (_: Throwable) {
              null
            }
        if (value is NfcAdapter) return value
      }
      // 2) 部分 ROM 带无参静态 getDefaultAdapter()
      val direct = Reflect.callStatic(NfcAdapter::class.java, "getDefaultAdapter") as? NfcAdapter
      if (direct != null) return direct
      // 3) NfcManager 路径
      val manager =
          try {
            context.getSystemService(Context.NFC_SERVICE)
          } catch (_: Throwable) {
            null
          }
      if (manager != null) {
        val adapter = Reflect.callByName(manager, "getDefaultAdapter") as? NfcAdapter
        if (adapter != null) return adapter
      }
    } catch (t: Throwable) {
      ctx.debug("fallback adapter 失败：${t.javaClass.simpleName}")
    } finally {
      bypass.remove()
    }
    ctx.debug("未取得真实 NfcAdapter 实例，getDefaultAdapter 返回 null")
    return null
  }

  // ---------------------------------------------------------------- reader mode

  /**
   * Reader Mode 注入：
   * - `enableReaderMode` 成功后启动 Handler 循环，按 autoReplay / repeatIntervalMs 周期回调
   *   `callback.onTagDiscovered(tag)`；
   * - `disableReaderMode` 停止对应循环（模拟停止时循环也会自己退出）。
   */
  private fun installReaderModeHooks(ctx: HookContext) {
    val adapterClass = ctx.clazz(ADAPTER_CLASS) ?: return

    val enable =
        Reflect.method(
            adapterClass,
            "enableReaderMode",
            Activity::class.java,
            NfcAdapter.ReaderCallback::class.java,
            Int::class.javaPrimitiveType!!,
            Bundle::class.java,
        )
    if (enable != null) {
      ctx.hook(enable, "nfc.enableReaderMode") { chain ->
        if (!active()) {
          // 模拟还没开：记下回调，等 isEnabled() 被调用（模拟已开启）时补注入
          rememberPending(chain)
          chain.proceed()
        } else {
          // 原逻辑失败（例如 NFC 硬件关闭）也要继续注入：模拟场景下 App 应当看到标签
          val original =
              try {
                chain.proceed()
              } catch (t: Throwable) {
                ctx.warn("enableReaderMode 原逻辑抛出 ${t.javaClass.simpleName}，继续注入模拟回调", t)
                null
              }
          try {
            startSession(ctx, chain.getArg(0) as? Activity, chain.getArg(1))
          } catch (t: Throwable) {
            ctx.warn("reader mode 注入失败", t)
          }
          original
        }
      }
    } else {
      ctx.debug("enableReaderMode 未找到，Reader Mode 注入不可用")
    }

    val disable = Reflect.method(adapterClass, "disableReaderMode", Activity::class.java)
    if (disable != null) {
      ctx.hook(disable, "nfc.disableReaderMode") { chain ->
        val activity =
            try {
              chain.getArg(0) as? Activity
            } catch (_: Throwable) {
              null
            }
        if (!active()) {
          // 模拟已停止：清掉可能残留的旧循环，再走原逻辑
          stopAllSessions("模拟已停止")
        } else {
          stopSession(activity, "App 调用了 disableReaderMode")
        }
        chain.proceed()
      }
    }
  }

  private fun rememberPending(chain: XposedInterface.Chain) {
    try {
      val activity = chain.getArg(0) as? Activity ?: return
      val callback = chain.getArg(1) ?: return
      if (pending.size >= PENDING_LIMIT) pending.clear()
      pending[activity] = WeakReference(callback)
    } catch (_: Throwable) {}
  }

  /** 模拟开始后，把之前记录下来的回调补上循环。 */
  private fun kickPendingSessions(ctx: HookContext) {
    val snapshot = synchronized(pending) { pending.entries.toList() }
    for ((activity, ref) in snapshot) {
      val callback = ref.get()
      if (callback == null) {
        pending.remove(activity)
        continue
      }
      if (sessions.containsKey(activity)) continue
      pending.remove(activity)
      startSession(ctx, activity, callback)
    }
  }

  private fun startSession(ctx: HookContext, activity: Activity?, callback: Any?) {
    if (activity == null || callback == null) return
    // 同一个 Activity 重复注册时先停旧的，避免出现两条循环同时回调
    stopSession(activity, "重新注册")
    val session = ReaderSession(ctx, activity, callback)
    sessions[activity] = session
    loopHandler.postDelayed(session, FIRST_DELAY_MS)
    ctx.log("reader mode 注入：${activity.javaClass.name}，间隔 ${intervalMs()}ms，自动重放=${autoReplay()}")
  }

  private fun stopSession(activity: Activity?, reason: String) {
    if (activity == null) {
      stopAllSessions(reason)
      return
    }
    sessions[activity]?.stop(reason)
    sessions.remove(activity)
  }

  private fun stopAllSessions(reason: String) {
    val snapshot = synchronized(sessions) { sessions.values.toList() }
    snapshot.forEach { it.stop(reason) }
    sessions.clear()
  }

  private fun unregisterSession(activity: Activity?) {
    if (activity == null) return
    sessions.remove(activity)
  }

  private fun autoReplay(): Boolean =
      try {
        ModuleState.config.nfc.autoReplay
      } catch (t: Throwable) {
        true
      }

  private fun intervalMs(): Long {
    val raw =
        try {
          ModuleState.config.activeNfcProfile(ModuleState.packageName)?.repeatIntervalMs
        } catch (t: Throwable) {
          null
        } ?: DEFAULT_INTERVAL_MS
    return raw.coerceIn(MIN_INTERVAL_MS, MAX_INTERVAL_MS)
  }

  /** 一个 Activity 的 reader mode 回放循环。 用弱引用持有 Activity / 回调，Activity 销毁后循环下一次 tick 自动退出，不会泄漏。 */
  private class ReaderSession(private val ctx: HookContext, activity: Activity, callback: Any) :
      Runnable {

    private val activityRef = WeakReference(activity)
    private val callbackRef = WeakReference(callback)
    private var deliveries = 0

    @Volatile
    var stopped: Boolean = false
      private set

    override fun run() {
      if (stopped) return
      // run() 跑在我们的 HandlerThread 上，一旦抛异常会变成进程级崩溃，因此整体兜住
      try {
        step()
      } catch (t: Throwable) {
        XLog.w(TAG, "NFC 回放循环异常，已停止", t)
        stop("循环内部异常")
      }
    }

    private fun step() {
      val callback = callbackRef.get()
      val activity = activityRef.get()
      if (callback == null || activity == null) {
        stop("Activity 或回调已被回收")
        return
      }
      // 每个循环 tick 都重新判断生效条件：模拟被停止时立即退出（「模拟停止」停止条件）
      if (!active()) {
        stop("模拟已停止")
        return
      }
      val spec = currentSpec()
      if (spec == null) {
        stop("没有可用的 NFC 模板")
        return
      }
      val tag = tagFor(spec)
      if (tag == null) {
        stop("Tag 构造失败（隐藏构造不可用）")
        return
      }
      deliveries++
      if (!invokeCallback(callback, tag)) {
        stop("onTagDiscovered 调用失败")
        return
      }
      ctx.debug("已投递虚拟标签 ID=${spec.idHex}（第 $deliveries 次）")
      if (autoReplay() && !stopped) {
        loopHandler.postDelayed(this, intervalMs())
      }
    }

    fun stop(reason: String) {
      if (stopped) return
      stopped = true
      loopHandler.removeCallbacks(this)
      unregisterSession(activityRef.get())
      ctx.debug("NFC 回放循环停止：$reason（累计投递 $deliveries 次）")
    }
  }

  /** 调 App 的 `ReaderCallback.onTagDiscovered(Tag)`。优先反射，兜底按公开接口直调。 */
  private fun invokeCallback(callback: Any, tag: Tag): Boolean =
      try {
        val hasMethod =
            Reflect.allMethods(callback.javaClass).any {
              it.name == "onTagDiscovered" && it.parameterCount == 1
            }
        if (hasMethod) {
          // 反射调用：App 用 Kotlin lambda / 匿名类 / 混淆桥接实现时都能命中
          Reflect.callByName(callback, "onTagDiscovered", tag)
          true
        } else if (callback is NfcAdapter.ReaderCallback) {
          // 兜底：ReaderCallback 是公开 API，直接按接口调用
          callback.onTagDiscovered(tag)
          true
        } else {
          false
        }
      } catch (t: Throwable) {
        XLog.w(TAG, "onTagDiscovered 调用失败（App 回调内部异常也算在这里）", t)
        false
      }

  // ---------------------------------------------------------------- Tag

  /** `Tag.getId()` / `Tag.getTechList()`：只对我们自己造的 Tag 返回模板值。 */
  private fun installTagHooks(ctx: HookContext) {
    if (ctx.clazz(TAG_CLASS) == null) return

    val getId = ctx.clazz(TAG_CLASS)?.let { Reflect.method(it, "getId") }
    if (getId != null) {
      ctx.hook(getId, "nfc.Tag.getId") { chain ->
        if (!active()) {
          chain.proceed()
        } else {
          val spec = specOfTag(chain.getThisObject() as? Tag)
          if (spec != null) {
            // 合成 Tag 的 mId 本来就是模板值，这里再兜一层，防某些 ROM 的 getter 走了别的路径
            NfcFactory.hexToBytes(spec.idHex)
          } else {
            chain.proceed()
          }
        }
      }
    }

    val getTechList = ctx.clazz(TAG_CLASS)?.let { Reflect.method(it, "getTechList") }
    if (getTechList != null) {
      ctx.hook(getTechList, "nfc.Tag.getTechList") { chain ->
        if (!active()) {
          chain.proceed()
        } else {
          val spec = specOfTag(chain.getThisObject() as? Tag)
          if (spec != null) spec.techList.toTypedArray() else chain.proceed()
        }
      }
    }
  }

  // ---------------------------------------------------------------- Ndef

  /**
   * `Ndef.get(Tag)` 与 Ndef 的只读 getter。
   *
   * 因为 NfcFactory 已经把 NDEF extras（ndefmsg / ndefmaxlength / ndefcardstate / ndeftype）一起伪造进
   * Tag，系统原生的 `Ndef.get()` 通常就能返回一个**真正可用**的 Ndef，这里优先用它； 只有当原值拿不到（例如模板的 techList 里没写
   * Ndef）时才自己反射构造一个。
   */
  private fun installNdefHooks(ctx: HookContext) {
    val ndefClass = ctx.clazz(NDEF_CLASS) ?: return

    val get = Reflect.method(ndefClass, "get", Tag::class.java)
    if (get != null) {
      ctx.hook(get, "nfc.Ndef.get") { chain ->
        if (!active()) {
          chain.proceed()
        } else {
          val tag =
              try {
                chain.getArg(0) as? Tag
              } catch (_: Throwable) {
                null
              }
          val spec = specOfTag(tag)
          val original =
              try {
                chain.proceed()
              } catch (t: Throwable) {
                ctx.debug("Ndef.get 原逻辑异常：${t.javaClass.simpleName}")
                null
              }
          if (original != null) {
            // 系统给的真实实例也挂在合成 Tag 上，登记起来以便后续按模板纠正读取
            if (spec != null) ndefRegistry.put(original, spec)
            original
          } else if (spec != null && tag != null) {
            ndefFor(ctx, tag, spec)
          } else {
            null
          }
        }
      }
    }

    hookNdefGetter(ctx, ndefClass, "getNdefMessage") { spec -> NfcFactory.buildNdefMessage(spec) }
    hookNdefGetter(ctx, ndefClass, "getCachedNdefMessage") { spec ->
      NfcFactory.buildNdefMessage(spec)
    }
    hookNdefGetter(ctx, ndefClass, "getMaxSize") { spec -> spec.maxSize }
    hookNdefGetter(ctx, ndefClass, "isWritable") { spec -> spec.writable }
    hookNdefGetter(ctx, ndefClass, "getType") { spec -> NfcFactory.ndefTypeName(spec) }

    // 写操作在虚拟标签上没有意义：静默成功，避免 App 收到 "Mock tags don't support this operation"
    val write = Reflect.method(ndefClass, "writeNdefMessage", NdefMessage::class.java)
    if (write != null) {
      ctx.hook(write, "nfc.Ndef.writeNdefMessage") { chain ->
        if (!active()) {
          chain.proceed()
        } else if (ndefRegistry.specOf(chain.getThisObject()) != null) {
          ctx.debug("忽略对虚拟标签的写入请求")
          null
        } else {
          chain.proceed()
        }
      }
    }
  }

  /** 统一挂 Ndef 的只读 getter：只对我们的合成 Ndef 生效。 */
  private inline fun hookNdefGetter(
      ctx: HookContext,
      ndefClass: Class<*>,
      name: String,
      crossinline value: (NfcTagSpec) -> Any?,
  ) {
    val method = Reflect.method(ndefClass, name) ?: return
    ctx.hook(method, "nfc.Ndef.$name") { chain ->
      if (!active()) {
        chain.proceed()
      } else {
        val spec = ndefRegistry.specOf(chain.getThisObject())
        if (spec == null) {
          chain.proceed()
        } else {
          try {
            value(spec)
          } catch (t: Throwable) {
            ctx.debug("$name 模板值生成失败：${t.javaClass.simpleName}")
            chain.proceed()
          }
        }
      }
    }
  }

  /**
   * 反射构造一个合成 Ndef： 首选 AOSP 的 `Ndef(Tag)`（要求 Tag 上有 NDEF extras，NfcFactory 已经准备好）， 再试部分 ROM 的
   * `Ndef(Tag, int, boolean, NdefMessage)`；全失败返回 null 并记录日志。
   */
  private fun ndefFor(ctx: HookContext, tag: Tag, spec: NfcTagSpec): Ndef? {
    if (cachedNdefTag === tag) {
      cachedNdef?.let {
        return it
      }
    }
    val message =
        try {
          NfcFactory.buildNdefMessage(spec)
        } catch (t: Throwable) {
          null
        }

    var instance =
        Reflect.constructByTypes(
            Ndef::class.java,
            arrayOf<Class<*>>(Tag::class.java),
            arrayOf<Any?>(tag),
        ) as? Ndef

    if (instance == null && message != null) {
      instance =
          Reflect.constructByTypes(
              Ndef::class.java,
              arrayOf<Class<*>>(
                  Tag::class.java,
                  Int::class.javaPrimitiveType!!,
                  Boolean::class.javaPrimitiveType!!,
                  NdefMessage::class.java,
              ),
              arrayOf<Any?>(tag, spec.maxSize, spec.writable, message),
          ) as? Ndef
    }

    if (instance == null) {
      ctx.warn("Ndef 合成失败：当前 ROM 的 Ndef 隐藏构造不可用，退回系统原值")
      return null
    }

    // 补齐内部字段（字段名来自 AOSP，失败无所谓，因为读取接口已经被 Hook 覆盖）
    Reflect.setField(instance, "mTag", tag)
    if (message != null) {
      Reflect.setField(instance, "mNdefMsg", message)
    }
    cachedNdefTag = tag
    cachedNdef = instance
    ndefRegistry.put(instance, spec)
    ctx.debug("已合成 Ndef 实例（${NfcFactory.ndefTypeName(spec)}）")
    return instance
  }

  // ---------------------------------------------------------------- TagTechnology

  /**
   * 合成 Ndef 的 `connect()` / `close()` / `isConnected()`： 真实实现会访问 `Tag.getTagService()`，而 mock tag 的
   * binder 是 null，会直接 NPE， 因此对我们造的实例改成无副作用的空实现。
   */
  private fun installTagTechnologyHooks(ctx: HookContext) {
    val base = ctx.clazz(BASIC_TECH_CLASS) ?: return

    val isConnected = Reflect.method(base, "isConnected")
    if (isConnected != null) {
      ctx.hook(isConnected, "nfc.BasicTagTechnology.isConnected") { chain ->
        if (!active()) {
          chain.proceed()
        } else if (specOfTag(tagOfTechnology(chain.getThisObject())) != null) {
          true
        } else {
          chain.proceed()
        }
      }
    }

    val connect = Reflect.method(base, "connect")
    if (connect != null) {
      ctx.hook(connect, "nfc.BasicTagTechnology.connect") { chain ->
        if (!active()) {
          chain.proceed()
        } else if (specOfTag(tagOfTechnology(chain.getThisObject())) != null) {
          null
        } else {
          chain.proceed()
        }
      }
    }

    val close = Reflect.method(base, "close")
    if (close != null) {
      ctx.hook(close, "nfc.BasicTagTechnology.close") { chain ->
        if (!active()) {
          chain.proceed()
        } else if (specOfTag(tagOfTechnology(chain.getThisObject())) != null) {
          null
        } else {
          chain.proceed()
        }
      }
    }
  }

  /** BasicTagTechnology 里的 `mTag` 字段（AOSP 里是 package-private final）。 */
  private fun tagOfTechnology(technology: Any?): Tag? {
    if (technology == null) return null
    return try {
      Reflect.getField(technology, "mTag") as? Tag
    } catch (_: Throwable) {
      null
    }
  }

  // ---------------------------------------------------------------- shared helpers

  /** 生效条件。所有 Hook 第一行都走这里；反射兜底期间返回 false（等价于走真实逻辑）。 */
  private fun active(): Boolean {
    if (bypass.get() == true) return false
    return try {
      ModuleState.featureEnabled(SimFeature.NFC)
    } catch (t: Throwable) {
      false
    }
  }

  private fun currentSpec(): NfcTagSpec? =
      try {
        ModuleState.config.activeNfcProfile(ModuleState.packageName)?.tag
      } catch (t: Throwable) {
        null
      }

  /** 模板 → 缓存的合成 Tag（模板不变时复用同一个实例）。 */
  @Synchronized
  private fun tagFor(spec: NfcTagSpec): Tag? {
    val cached = cachedTag
    if (cached != null && cachedTagSpec == spec) return cached
    val built = NfcFactory.buildTag(spec)
    if (built == null) {
      XLog.w(TAG, "Tag 构造失败：隐藏构造器不可用（可能缺少 hidden api 豁免）")
      return null
    }
    cachedTagSpec = spec
    cachedTag = built
    tagRegistry.put(built, spec)
    return built
  }

  @Synchronized
  private fun specOfTag(tag: Tag?): NfcTagSpec? {
    if (tag == null) return null
    tagRegistry.specOf(tag)?.let {
      return it
    }
    val cached = cachedTag
    val spec = cachedTagSpec
    return if (cached != null && spec != null && cached === tag) spec else null
  }

  private fun createLoopHandler(): Handler =
      try {
        val thread = HandlerThread("LocationInfo-NFC")
        thread.start()
        Handler(thread.looper)
      } catch (t: Throwable) {
        XLog.w(TAG, "无法创建 NFC 回放线程，退回主线程", t)
        Handler(Looper.getMainLooper())
      }

  /** 身份语义的「合成对象 → 模板」表。 用 IdentityHashMap 而不是 equals：系统的 Tag/Ndef 没有可靠的 equals 语义。 */
  private class SpecRegistry {

    private val map = IdentityHashMap<Any, NfcTagSpec>()

    fun put(key: Any, spec: NfcTagSpec) {
      synchronized(map) {
        if (map.size >= REGISTRY_LIMIT) map.clear()
        map[key] = spec
      }
    }

    fun specOf(key: Any?): NfcTagSpec? {
      if (key == null) return null
      return synchronized(map) { map[key] }
    }
  }
}

package com.zz.douyin.hook;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Toast;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import com.zz.douyin.FilterPreferences;

/**
 * 短剧页插播广告自动跳过。
 *
 * <p>内容过滤的通用“跳过广告”依赖信息流面板定位当前作品，在短剧页不一定能取到。这里在短剧页
 * 自己的切换回调里判断当前作品是不是广告，是就翻到下一页。
 *
 * <p>不同抖音版本的混淆程度不同（有的版本连 {@code VerticalViewPager.getCurrentItem/setCurrentItem}
 * 都被混淆），因此所有名称都是可选的：
 * <ul>
 *   <li>触发点（任一存在即可）：A {@code InterceptMoveFrameLayout} 中带 {@code Aweme} 参数的方法；
 *       B {@code SeriesVideoPlayDetailPageFragment.onAwemeChange(Aweme)}；C 分页器停用方法收到
 *       {@code PlayletAd...: start} 原因时（由 {@link PlayletLockHooks} 转发，不带作品）。</li>
 *   <li>翻页：有 {@code getCurrentItem()} 与 {@code setCurrentItem(int, boolean)} 就直接平滑翻页；
 *       38.4.0 只剩 {@code setCurrentItem(int)}（排版完成后同样平滑滚动），也直接翻页；
 *       都没有才对分页器注入一次合成上滑（分页器停用已被 {@link PlayletLockHooks} 解除）。</li>
 *   <li>往回滑判断：看用户在短剧页最后一次竖向滑动的方向（触摸经
 *       {@code InterceptMoveFrameLayout} 转发进来），不依赖页码。</li>
 * </ul>
 *
 * <p>受模块总开关与设置页“自动跳过短剧广告”控制（独立于信息流的“广告”跳过）；
 * 同一分页器同时只处理一次。成功、失败与启动状态的 Toast 提示可在设置页分别开关
 * （默认只提示失败）。
 */
final class PlayletAdSkipper {
    private static final String LAYOUT_CLASS =
            "com.ss.android.ugc.aweme.playlet.pocket.InterceptMoveFrameLayout";
    private static final String FRAGMENT_CLASS =
            "com.ss.android.ugc.aweme.playlet.pocket.SeriesVideoPlayDetailPageFragment";
    private static final String PAGER_CLASS =
            "com.ss.android.ugc.aweme.common.widget.VerticalViewPager";
    private static final String AWEME_CLASS = "com.ss.android.ugc.aweme.feed.model.Aweme";
    private static final String NOTICE_PREFIX = "抖仙人：";

    private static final long FIRST_ATTEMPT_DELAY_MS = 350L;
    private static final long RETRY_DELAY_MS = 500L;
    private static final int MAX_ATTEMPTS = 8;
    private static final long VERIFY_DELAY_MS = 1_000L;
    /** 跳过后这段时间内忽略同一分页器的新触发，防止迟到的触发点再翻一页。 */
    private static final long SKIP_COOLDOWN_MS = 2_500L;
    /** 用户往回滑后这段时间内到达的广告不跳。 */
    private static final long BACK_SWIPE_WINDOW_MS = 3_000L;
    private static final float SWIPE_THRESHOLD_DP = 48f;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    /** 分页器状态。只在主线程访问。 */
    private static final Map<View, PagerState> STATES = new WeakHashMap<>();
    private static final Map<Class<?>, Field> PAGER_FIELDS = new WeakHashMap<>();
    private static final AtomicBoolean STATUS_SHOWN = new AtomicBoolean();

    private static Class<?> pagerClass;
    private static Class<?> fragmentClass;
    private static Method getCurrentItem;
    private static Method setCurrentItem;
    /** 38.4.0 没有 {@code setCurrentItem(int, boolean)}，只有 {@code setCurrentItem(int)}。 */
    private static Method setCurrentItemSingle;
    private static Method awemeGetAd;
    private static Field awemeIsAd;
    private static Field awemeRawAd;
    private static Field playletInfoField;
    private static volatile boolean installed;
    private static volatile boolean itemSignals;
    private static volatile String status = "未安装";
    private static volatile SharedPreferences preferences;

    /** 用户在短剧页最后一次竖向滑动。只在主线程访问。 */
    private static float touchDownY;
    private static long lastBackSwipeAt;
    private static long lastForwardSwipeAt;

    private PlayletAdSkipper() {}

    private static final class PagerState {
        /** A/B 触发点报告的作品切换次数，用于判断是否已离开广告。 */
        int generation;
        /** 安排跳过时广告所在的切换次数；处理中又报告同一广告时更新。 */
        int expectedGeneration;
        boolean pending;
        long lastSkipAt;
    }

    static void install(DouyinModule module, ClassLoader loader, SharedPreferences settings)
            throws Exception {
        preferences = settings;
        try {
            pagerClass = Class.forName(PAGER_CLASS, false, loader);
            Class<?> awemeClass = Class.forName(AWEME_CLASS, false, loader);
            getCurrentItem = findMethodOrNull(pagerClass, "getCurrentItem");
            setCurrentItem = findMethodOrNull(pagerClass, "setCurrentItem", int.class, boolean.class);
            if (setCurrentItem == null) {
                setCurrentItemSingle = findMethodOrNull(pagerClass, "setCurrentItem", int.class);
            }
            awemeGetAd = findMethodOrNull(awemeClass, "getAd");
            awemeIsAd = findFieldOrNull(awemeClass, "isAd");
            awemeRawAd = findFieldOrNull(awemeClass, "awemeRawAd");
            playletInfoField = findFieldOrNull(awemeClass, "adPlayletExtraInfo");
            if (awemeGetAd == null && awemeIsAd == null && awemeRawAd == null) {
                throw new NoSuchMethodException("Aweme.getAd/isAd/awemeRawAd");
            }

            int layoutHooks = hookLayoutBinders(module, loader, awemeClass);
            int fragmentHooks = hookFragmentAwemeChange(module, loader, awemeClass);
            itemSignals = layoutHooks + fragmentHooks > 0;
            installed = true;
            status = "就绪(A" + layoutHooks + " B" + fragmentHooks + " C "
                    + (canPageDirectly() ? "直接翻页" : "模拟上滑") + ")";
            module.log(Log.INFO, DouyinModule.TAG, "playlet ad auto skip " + status);
        } catch (Exception error) {
            status = "安装失败(" + describe(error) + ")";
            throw error;
        }
    }

    private static boolean canPageDirectly() {
        return getCurrentItem != null && (setCurrentItem != null || setCurrentItemSingle != null);
    }

    private static int hookLayoutBinders(DouyinModule module, ClassLoader loader,
                                         Class<?> awemeClass) {
        Class<?> layout;
        try {
            layout = Class.forName(LAYOUT_CLASS, false, loader);
        } catch (ClassNotFoundException missing) {
            return 0;
        }
        int hooked = 0;
        for (Method method : layout.getDeclaredMethods()) {
            int awemeIndex = awemeParamIndex(method, awemeClass);
            if (Modifier.isStatic(method.getModifiers()) || awemeIndex < 0) {
                continue;
            }
            module.hook(method)
                    .setId("douyin-playlet-ad-autoskip-layout-" + method.getName())
                    .setExceptionMode(DouyinModule.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object result = chain.proceed();
                        View view = (View) chain.getThisObject();
                        Object aweme = chain.getArgs().get(awemeIndex);
                        MAIN.post(() -> onItemChanged(module, findPager(view), aweme, "A"));
                        return result;
                    });
            hooked++;
        }
        return hooked;
    }

    private static int hookFragmentAwemeChange(DouyinModule module, ClassLoader loader,
                                               Class<?> awemeClass) {
        try {
            fragmentClass = Class.forName(FRAGMENT_CLASS, false, loader);
        } catch (ClassNotFoundException missing) {
            return 0;
        }
        int hooked = 0;
        for (Class<?> type = fragmentClass; type != null && type != Object.class;
             type = type.getSuperclass()) {
            for (Method method : type.getDeclaredMethods()) {
                int awemeIndex = awemeParamIndex(method, awemeClass);
                if (!"onAwemeChange".equals(method.getName())
                        || Modifier.isStatic(method.getModifiers())
                        || Modifier.isAbstract(method.getModifiers())
                        || awemeIndex < 0) {
                    continue;
                }
                module.hook(method)
                        .setId("douyin-playlet-ad-autoskip-fragment-" + type.getName())
                        .setExceptionMode(DouyinModule.ExceptionMode.PROTECTIVE)
                        .intercept(chain -> {
                            Object result = chain.proceed();
                            Object fragment = chain.getThisObject();
                            if (fragmentClass.isInstance(fragment)) {
                                Object aweme = chain.getArgs().get(awemeIndex);
                                MAIN.post(() -> onItemChanged(module,
                                        pagerFromObject(fragment), aweme, "B"));
                            }
                            return result;
                        });
                hooked++;
            }
            if (hooked > 0) {
                break;
            }
        }
        return hooked;
    }

    /** 由短剧页触摸拦截钩子转发用户触摸，记录最后一次竖向滑动方向。在主线程调用。 */
    static void onUserTouch(View view, MotionEvent event) {
        if (event == null || view == null) {
            return;
        }
        try {
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                touchDownY = event.getRawY();
            } else if (action == MotionEvent.ACTION_UP) {
                float density = view.getResources().getDisplayMetrics().density;
                float dy = event.getRawY() - touchDownY;
                long now = SystemClock.uptimeMillis();
                if (dy > SWIPE_THRESHOLD_DP * density) {
                    lastBackSwipeAt = now;
                } else if (dy < -SWIPE_THRESHOLD_DP * density) {
                    lastForwardSwipeAt = now;
                }
            }
        } catch (RuntimeException ignored) {
            // 只是方向记录；失败不能影响触摸分发，否则框架会退回原拦截逻辑。
        }
    }

    /** 触发点 C：分页器停用方法收到短剧广告“开始阻断”的原因。可在任意线程调用。 */
    static void onAdLockStart(DouyinModule module, Object pager) {
        if (!installed || !(pager instanceof View view)) {
            return;
        }
        MAIN.post(() -> schedule(module, view, null, "C"));
    }

    /** 进程启动后的第一个 Activity 显示一次安装结果。 */
    static void onActivityResumed(Context context) {
        if (context == null || !STATUS_SHOWN.compareAndSet(false, true)) {
            return;
        }
        if (installed) {
            if (FilterPreferences.readNotifyPlayletStatus(preferences)) {
                notice(context, "短剧广告自动跳过" + status);
            }
        } else {
            failure(context, "短剧广告自动跳过" + status);
        }
    }

    private static void onItemChanged(DouyinModule module, View pager, Object aweme,
                                      String source) {
        if (!ImmersiveUi.isModuleEnabled()) {
            return;
        }
        if (pager == null) {
            if (aweme != null && isAd(aweme)) {
                failure(null, "短剧广告自动跳过失败(" + source + "找不到分页器)");
            }
            return;
        }
        PagerState state = state(pager);
        state.generation++;
        if (aweme == null || !isAd(aweme) || isForcePlayFinished(aweme)) {
            return;
        }
        if (state.pending) {
            // 触发点 C 可能先到：仍是同一则广告，更新预期，避免被当成已离开。
            state.expectedGeneration = state.generation;
            return;
        }
        schedule(module, pager, aweme, source);
    }

    private static void schedule(DouyinModule module, View pager, Object aweme, String source) {
        if (!ImmersiveUi.isModuleEnabled() || !FilterPreferences.readPlayletAutoSkip(preferences)) {
            return;
        }
        long now = SystemClock.uptimeMillis();
        if (lastBackSwipeAt > lastForwardSwipeAt && now - lastBackSwipeAt < BACK_SWIPE_WINDOW_MS) {
            module.log(Log.INFO, DouyinModule.TAG,
                    "playlet ad reached by swiping back; not skipping");
            return;
        }
        PagerState state = state(pager);
        if (state.pending || now - state.lastSkipAt < SKIP_COOLDOWN_MS) {
            return;
        }
        state.pending = true;
        state.expectedGeneration = state.generation;
        int position = currentItem(pager);
        module.log(Log.INFO, DouyinModule.TAG, "playlet ad at " + position
                + " via " + source + "; scheduling auto skip");
        MAIN.postDelayed(
                () -> attemptSkip(module, pager, aweme, position, 1),
                FIRST_ATTEMPT_DELAY_MS);
    }

    private static void attemptSkip(DouyinModule module, View pager, Object aweme,
                                    int position, int attempt) {
        PagerState state = state(pager);
        int generation = state.expectedGeneration;
        if (!pager.isAttachedToWindow()
                || movedAway(pager, state, position, generation)
                || (aweme != null && isForcePlayFinished(aweme))) {
            // 用户已自己滑走、页面已关闭或广告已看完，不再处理。
            state.pending = false;
            return;
        }

        boolean started;
        String failureReason = null;
        boolean direct = canPageDirectly() && position >= 0;
        String mode = direct
                ? (setCurrentItem != null ? "直接翻页" : "直接翻页·单参数")
                : "模拟上滑";
        if (direct) {
            started = ImmersiveUi.claimDirectSkip();
            if (started) {
                try {
                    if (setCurrentItem != null) {
                        setCurrentItem.invoke(pager, position + 1, true);
                    } else {
                        setCurrentItemSingle.invoke(pager, position + 1);
                    }
                } catch (ReflectiveOperationException | RuntimeException error) {
                    module.log(Log.WARN, DouyinModule.TAG, "playlet ad auto skip failed", error);
                    failureReason = describe(error);
                }
            }
        } else {
            started = ImmersiveUi.swipePagerToNext(pager, "playlet ad");
        }

        if (failureReason != null) {
            state.pending = false;
            failure(pager.getContext(), "短剧广告自动跳过失败(" + failureReason + ")");
            return;
        }
        if (!started) {
            if (attempt < MAX_ATTEMPTS) {
                MAIN.postDelayed(
                        () -> attemptSkip(module, pager, aweme, position, attempt + 1),
                        RETRY_DELAY_MS);
            } else {
                state.pending = false;
                failure(pager.getContext(), "短剧广告自动跳过失败(一直有其他翻页)");
            }
            return;
        }

        state.lastSkipAt = SystemClock.uptimeMillis();
        MAIN.postDelayed(() -> {
            state.pending = false;
            Boolean moved = verifyMoved(pager, state, position, generation);
            if (Boolean.FALSE.equals(moved)) {
                module.log(Log.INFO, DouyinModule.TAG, "playlet ad auto skip did not move, mode="
                        + mode);
                failure(pager.getContext(), "短剧广告自动跳过失败(" + mode + "没有翻到下一页)");
            } else {
                module.log(Log.INFO, DouyinModule.TAG, "playlet ad auto skipped, mode=" + mode
                        + ", moved=" + moved);
                if (FilterPreferences.readNotifyPlayletSkipSuccess(preferences)) {
                    notice(pager.getContext(), "已跳过短剧广告(" + mode + ")");
                }
            }
        }, VERIFY_DELAY_MS);
    }

    /** 是否已离开安排跳过时的那一页。 */
    private static boolean movedAway(View pager, PagerState state, int position, int generation) {
        if (position >= 0 && getCurrentItem != null) {
            return currentItem(pager) != position;
        }
        return state.generation != generation;
    }

    /** 翻页结果：true 已翻页，false 没翻，null 无法判断（没有页码也没有 A/B 触发点）。 */
    private static Boolean verifyMoved(View pager, PagerState state, int position, int generation) {
        if (position >= 0 && getCurrentItem != null) {
            return currentItem(pager) != position;
        }
        if (itemSignals) {
            return state.generation != generation;
        }
        return null;
    }

    private static PagerState state(View pager) {
        PagerState state = STATES.get(pager);
        if (state == null) {
            state = new PagerState();
            STATES.put(pager, state);
        }
        return state;
    }

    private static int awemeParamIndex(Method method, Class<?> awemeClass) {
        Class<?>[] params = method.getParameterTypes();
        for (int i = 0; i < params.length; i++) {
            if (params[i] == awemeClass) {
                return i;
            }
        }
        return -1;
    }

    /** 先找对象里类型为分页器的字段，找不到再在子视图里找。 */
    private static View findPager(View root) {
        View fromField = pagerFromObject(root);
        return fromField != null ? fromField : findPagerChild(root);
    }

    private static View pagerFromObject(Object owner) {
        if (owner == null || pagerClass == null) {
            return null;
        }
        Class<?> type = owner.getClass();
        Field field;
        synchronized (PAGER_FIELDS) {
            if (PAGER_FIELDS.containsKey(type)) {
                field = PAGER_FIELDS.get(type);
            } else {
                field = locatePagerField(type);
                PAGER_FIELDS.put(type, field);
            }
        }
        if (field == null) {
            return null;
        }
        try {
            Object value = field.get(owner);
            return value instanceof View view && view.isAttachedToWindow() ? view : null;
        } catch (IllegalAccessException | RuntimeException error) {
            return null;
        }
    }

    private static Field locatePagerField(Class<?> type) {
        for (Class<?> current = type; current != null && current != Object.class;
             current = current.getSuperclass()) {
            for (Field field : current.getDeclaredFields()) {
                if (!Modifier.isStatic(field.getModifiers())
                        && pagerClass.isAssignableFrom(field.getType())) {
                    field.setAccessible(true);
                    return field;
                }
            }
        }
        return null;
    }

    private static View findPagerChild(View node) {
        if (pagerClass.isInstance(node)) {
            return node;
        }
        if (node instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                View found = findPagerChild(group.getChildAt(i));
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    private static int currentItem(View pager) {
        if (getCurrentItem == null) {
            return -1;
        }
        try {
            Object value = getCurrentItem.invoke(pager);
            return value instanceof Integer number ? number : -1;
        } catch (ReflectiveOperationException | RuntimeException error) {
            return -1;
        }
    }

    private static boolean isAd(Object aweme) {
        try {
            if (awemeGetAd != null) {
                return Boolean.TRUE.equals(awemeGetAd.invoke(aweme));
            }
            if (awemeIsAd != null && awemeIsAd.getBoolean(aweme)) {
                return true;
            }
            return awemeRawAd != null && awemeRawAd.get(aweme) != null;
        } catch (ReflectiveOperationException | RuntimeException error) {
            return false;
        }
    }

    private static boolean isForcePlayFinished(Object aweme) {
        if (playletInfoField == null) {
            return false;
        }
        try {
            Object info = playletInfoField.get(aweme);
            if (info == null) {
                return false;
            }
            Field finished = findFieldOrNull(info.getClass(), "isForcePlayFinished");
            return finished != null && finished.getBoolean(info);
        } catch (ReflectiveOperationException | RuntimeException error) {
            return false;
        }
    }

    private static Method findMethodOrNull(Class<?> type, String name, Class<?>... params) {
        for (Class<?> current = type; current != null; current = current.getSuperclass()) {
            try {
                Method method = current.getDeclaredMethod(name, params);
                method.setAccessible(true);
                return method;
            } catch (NoSuchMethodException ignored) {
                // 继续往父类找。
            }
        }
        return null;
    }

    private static Field findFieldOrNull(Class<?> type, String name) {
        for (Class<?> current = type; current != null; current = current.getSuperclass()) {
            try {
                Field field = current.getDeclaredField(name);
                field.setAccessible(true);
                return field;
            } catch (NoSuchFieldException ignored) {
                // 继续往父类找。
            }
        }
        return null;
    }

    private static String describe(Throwable error) {
        Throwable cause = error;
        while (cause.getCause() != null && cause.getCause() != cause) {
            cause = cause.getCause();
        }
        String message = cause.getMessage();
        return cause.getClass().getSimpleName()
                + (message == null || message.isEmpty() ? "" : ": " + message);
    }

    /** 失败类提示，受设置页“跳过失败提示”控制。 */
    private static void failure(Context context, String text) {
        if (FilterPreferences.readNotifyPlayletSkipFailure(preferences)) {
            notice(context, text);
        }
    }

    private static void notice(Context context, String text) {
        MAIN.post(() -> {
            Context target = context != null ? context.getApplicationContext() : currentApp();
            if (target != null) {
                Toast.makeText(target, NOTICE_PREFIX + text, Toast.LENGTH_SHORT).show();
            }
        });
    }

    private static Context currentApp() {
        try {
            Class<?> activityThread = Class.forName("android.app.ActivityThread");
            Object app = activityThread.getMethod("currentApplication").invoke(null);
            return app instanceof Context context ? context : null;
        } catch (ReflectiveOperationException | RuntimeException error) {
            return null;
        }
    }
}

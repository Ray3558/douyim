package com.zz.douyin.hook;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewParent;
import android.view.ViewGroup;
import android.widget.Toast;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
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
 *   <li>往回滑判断：看用户最后一次竖向滑动的方向（由 Activity 触摸钩子转发，直屏横屏通用），
 *       不依赖页码。</li>
 *   <li>横屏：触发自 {@code LandscapeAdInterceptMovePresenter} 的阻断设置方法（由
 *       {@link PlayletLockHooks} 转发），翻页用 androidx {@code ViewPager2.setCurrentItem}。</li>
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
    /** 横屏短剧用 ViewPager2 翻页；androidx 公共 API 未混淆。 */
    private static final String VIEW_PAGER2_CLASS = "androidx.viewpager2.widget.ViewPager2";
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
    private static Class<?> viewPager2Class;
    private static Method pager2GetCurrentItem;
    private static Method pager2SetCurrentItem;
    /** 横屏 presenter 类上类型为 View 的字段，用来定位它所在的 ViewPager2。 */
    private static final Map<Class<?>, Field[]> ANCHOR_FIELDS = new WeakHashMap<>();
    private static Method awemeGetAd;
    private static Field awemeIsAd;
    private static Field awemeRawAd;
    /** 短剧“看广告解锁”作品的配置；带它的作品不自动跳过。 */
    private static Field awemeAdUnlockConfig;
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
            awemeAdUnlockConfig = findFieldOrNull(awemeClass, "adChargePassiveUnlockConfig");
            playletInfoField = findFieldOrNull(awemeClass, "adPlayletExtraInfo");
            if (awemeGetAd == null && awemeIsAd == null && awemeRawAd == null) {
                throw new NoSuchMethodException("Aweme.getAd/isAd/awemeRawAd");
            }

            resolveViewPager2(loader);
            int layoutHooks = hookLayoutBinders(module, loader, awemeClass);
            int fragmentHooks = hookFragmentAwemeChange(module, loader, awemeClass);
            itemSignals = layoutHooks + fragmentHooks > 0;
            installed = true;
            status = "就绪(A" + layoutHooks + " B" + fragmentHooks + " C "
                    + (canPageDirectly() ? "直接翻页" : "模拟上滑")
                    + " 横屏" + (pager2SetCurrentItem != null ? "可用" : "不可用") + ")";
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

    /**
     * 横屏短剧：{@link PlayletLockHooks} 在 {@code LandscapeAdInterceptMovePresenter} 要开始阻断
     * （参数为 true）时转发进来。presenter 绑定的整页 View 挂在横屏 ViewPager2 里，
     * 往上找到它后直接 {@code setCurrentItem(当前 + 1, true)}，不受 {@code setUserInputEnabled} 影响。
     */
    static void onLandscapeAdLock(DouyinModule module, Object presenter) {
        if (!installed || pager2SetCurrentItem == null || presenter == null) {
            return;
        }
        MAIN.post(() -> {
            View anchor = anchorView(presenter);
            View pager = anchor == null ? null : findViewPager2(anchor);
            if (pager == null) {
                failure(anchor == null ? null : anchor.getContext(),
                        "短剧广告自动跳过失败(横屏找不到翻页器)");
                return;
            }
            if (!beginSkip(module, pager)) {
                return;
            }
            int position = pager2CurrentItem(pager);
            module.log(Log.INFO, DouyinModule.TAG, "playlet landscape ad at " + position
                    + "; scheduling auto skip");
            MAIN.postDelayed(() -> attemptLandscapeSkip(module, pager, position, 1),
                    FIRST_ATTEMPT_DELAY_MS);
        });
    }

    private static void attemptLandscapeSkip(DouyinModule module, View pager, int position,
                                             int attempt) {
        PagerState state = state(pager);
        if (!pager.isAttachedToWindow() || position < 0 || pager2CurrentItem(pager) != position) {
            state.pending = false;
            return;
        }
        if (!ImmersiveUi.claimDirectSkip()) {
            if (attempt < MAX_ATTEMPTS) {
                MAIN.postDelayed(
                        () -> attemptLandscapeSkip(module, pager, position, attempt + 1),
                        RETRY_DELAY_MS);
            } else {
                state.pending = false;
                failure(pager.getContext(), "短剧广告自动跳过失败(横屏一直有其他翻页)");
            }
            return;
        }
        try {
            pager2SetCurrentItem.invoke(pager, position + 1, true);
        } catch (ReflectiveOperationException | RuntimeException error) {
            state.pending = false;
            module.log(Log.WARN, DouyinModule.TAG, "playlet landscape auto skip failed", error);
            failure(pager.getContext(), "短剧广告自动跳过失败(横屏 " + describe(error) + ")");
            return;
        }
        state.lastSkipAt = SystemClock.uptimeMillis();
        MAIN.postDelayed(() -> {
            state.pending = false;
            if (pager2CurrentItem(pager) == position) {
                module.log(Log.INFO, DouyinModule.TAG, "playlet landscape auto skip did not move");
                failure(pager.getContext(), "短剧广告自动跳过失败(横屏直接翻页没有翻到下一页)");
            } else {
                module.log(Log.INFO, DouyinModule.TAG,
                        "playlet landscape ad auto skipped from " + position);
                if (FilterPreferences.readNotifyPlayletSkipSuccess(preferences)) {
                    notice(pager.getContext(), "已跳过短剧广告(横屏直接翻页)");
                }
            }
        }, VERIFY_DELAY_MS);
    }

    private static void resolveViewPager2(ClassLoader loader) {
        try {
            viewPager2Class = Class.forName(VIEW_PAGER2_CLASS, false, loader);
            pager2GetCurrentItem = viewPager2Class.getMethod("getCurrentItem");
            pager2SetCurrentItem = viewPager2Class.getMethod("setCurrentItem",
                    int.class, boolean.class);
        } catch (ReflectiveOperationException | RuntimeException error) {
            viewPager2Class = null;
            pager2GetCurrentItem = null;
            pager2SetCurrentItem = null;
        }
    }

    /** presenter 上第一个已挂到窗口的 View 字段。 */
    private static View anchorView(Object presenter) {
        Field[] fields;
        synchronized (ANCHOR_FIELDS) {
            fields = ANCHOR_FIELDS.get(presenter.getClass());
            if (fields == null) {
                List<Field> found = new ArrayList<>();
                for (Class<?> type = presenter.getClass(); type != null && type != Object.class;
                     type = type.getSuperclass()) {
                    for (Field field : type.getDeclaredFields()) {
                        if (!Modifier.isStatic(field.getModifiers())
                                && View.class.isAssignableFrom(field.getType())) {
                            field.setAccessible(true);
                            found.add(field);
                        }
                    }
                }
                fields = found.toArray(new Field[0]);
                ANCHOR_FIELDS.put(presenter.getClass(), fields);
            }
        }
        for (Field field : fields) {
            try {
                Object value = field.get(presenter);
                if (value instanceof View view && view.isAttachedToWindow()) {
                    return view;
                }
            } catch (IllegalAccessException | RuntimeException ignored) {
                // 换下一个字段。
            }
        }
        return null;
    }

    /** 先找最近的 ViewPager2 祖先；找不到再在整个窗口里找一个正在显示的。 */
    private static View findViewPager2(View anchor) {
        for (ViewParent parent = anchor.getParent(); parent != null;
             parent = parent.getParent()) {
            if (viewPager2Class.isInstance(parent)) {
                return (View) parent;
            }
        }
        return findShownViewPager2(anchor.getRootView());
    }

    private static View findShownViewPager2(View node) {
        if (viewPager2Class.isInstance(node) && node.isShown()) {
            return node;
        }
        if (node instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                View found = findShownViewPager2(group.getChildAt(i));
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    private static int pager2CurrentItem(View pager) {
        try {
            Object value = pager2GetCurrentItem.invoke(pager);
            return value instanceof Integer number ? number : -1;
        } catch (ReflectiveOperationException | RuntimeException error) {
            return -1;
        }
    }

    /** 记录用户最后一次竖向滑动方向（由 Activity 触摸钩子转发，直屏横屏通用）。在主线程调用。 */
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
        if (aweme == null || !isAd(aweme) || isForcePlayFinished(aweme) || isAdUnlock(aweme)) {
            return;
        }
        if (state.pending) {
            // 触发点 C 可能先到：仍是同一则广告，更新预期，避免被当成已离开。
            state.expectedGeneration = state.generation;
            return;
        }
        schedule(module, pager, aweme, source);
    }

    /**
     * 直屏、横屏共用的前置判断：开关、往回滑、同一翻页器是否正在处理或刚跳过。
     * 通过时把该翻页器标为处理中。主线程调用。
     */
    private static boolean beginSkip(DouyinModule module, View pager) {
        if (!ImmersiveUi.isModuleEnabled() || !FilterPreferences.readPlayletAutoSkip(preferences)) {
            return false;
        }
        long now = SystemClock.uptimeMillis();
        if (lastBackSwipeAt > lastForwardSwipeAt && now - lastBackSwipeAt < BACK_SWIPE_WINDOW_MS) {
            module.log(Log.INFO, DouyinModule.TAG,
                    "playlet ad reached by swiping back; not skipping");
            return false;
        }
        PagerState state = state(pager);
        if (state.pending || now - state.lastSkipAt < SKIP_COOLDOWN_MS) {
            return false;
        }
        state.pending = true;
        state.expectedGeneration = state.generation;
        return true;
    }

    private static void schedule(DouyinModule module, View pager, Object aweme, String source) {
        if (!beginSkip(module, pager)) {
            return;
        }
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

    /** 看广告解锁付费集数的作品：用户要看完它才能解锁，不能自动跳过。 */
    private static boolean isAdUnlock(Object aweme) {
        try {
            return awemeAdUnlockConfig != null && awemeAdUnlockConfig.get(aweme) != null;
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

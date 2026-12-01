package com.zz.douyin.hook;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Toast;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 短剧页插播广告自动跳过。
 *
 * <p>内容过滤的通用“跳过广告”依赖信息流面板定位当前作品并注入滑动手势，在短剧页不一定能取到。
 * 这里在短剧页自己的切换回调里判断当前作品是不是广告，是就直接对分页器调用
 * {@code setCurrentItem(当前 + 1, true)}；它不受分页器停用标记影响。
 *
 * <p>不同抖音版本的混淆名不同，因此同时挂三个触发点，任一存在即可：
 * <ol>
 *   <li>A：{@code InterceptMoveFrameLayout} 中带 {@code Aweme} 参数的方法（39.9.0 为 {@code LIZIZ(Aweme)}）；</li>
 *   <li>B：{@code SeriesVideoPlayDetailPageFragment.onAwemeChange(Aweme)}，接口方法名未混淆；</li>
 *   <li>C：分页器停用方法收到 {@code PlayletAd...start} 原因时（由 {@link PlayletLockHooks} 转发），
 *       不带作品，只按“广告开始阻断”处理。</li>
 * </ol>
 *
 * <p>受模块总开关与内容过滤“跳过广告”控制；用户往回滑到广告时不跳，以便仍能滑回上一集。
 * 同一分页器同一位置只处理一次。跳过结果以 Toast 提示。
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
    private static final long VERIFY_DELAY_MS = 700L;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    /** 每个分页器上一次切换到的位置，用来判断用户是不是往回滑。只在主线程访问。 */
    private static final Map<View, Integer> LAST_POSITION = new WeakHashMap<>();
    /** 每个分页器最近一次“往回滑”到达的位置，触发点 C 晚于 A/B 到达时据此判断方向。只在主线程访问。 */
    private static final Map<View, Integer> BACK_AT = new WeakHashMap<>();
    /** 正在处理的“分页器#位置”，避免多个触发点重复翻页；处理结束即移除。只在主线程访问。 */
    private static final Set<String> PENDING = new HashSet<>();
    private static final Map<Class<?>, Field> PAGER_FIELDS = new WeakHashMap<>();
    private static final AtomicBoolean STATUS_SHOWN = new AtomicBoolean();

    private static Class<?> pagerClass;
    private static Class<?> fragmentClass;
    private static Method getCurrentItem;
    private static Method setCurrentItem;
    private static Method awemeGetAd;
    private static Field awemeIsAd;
    private static Field awemeRawAd;
    private static Field playletInfoField;
    private static volatile boolean installed;
    private static volatile String status = "未安装";

    private PlayletAdSkipper() {}

    static void install(DouyinModule module, ClassLoader loader) throws Exception {
        try {
            pagerClass = Class.forName(PAGER_CLASS, false, loader);
            Class<?> awemeClass = Class.forName(AWEME_CLASS, false, loader);
            getCurrentItem = findMethod(pagerClass, "getCurrentItem");
            setCurrentItem = findMethod(pagerClass, "setCurrentItem", int.class, boolean.class);
            awemeGetAd = findMethodOrNull(awemeClass, "getAd");
            awemeIsAd = findFieldOrNull(awemeClass, "isAd");
            awemeRawAd = findFieldOrNull(awemeClass, "awemeRawAd");
            playletInfoField = findFieldOrNull(awemeClass, "adPlayletExtraInfo");
            if (awemeGetAd == null && awemeIsAd == null && awemeRawAd == null) {
                throw new NoSuchMethodException("Aweme.getAd/isAd/awemeRawAd");
            }

            int layoutHooks = hookLayoutBinders(module, loader, awemeClass);
            int fragmentHooks = hookFragmentAwemeChange(module, loader, awemeClass);
            installed = true;
            status = "就绪(A" + layoutHooks + " B" + fragmentHooks + " C)";
            module.log(Log.INFO, DouyinModule.TAG, "playlet ad auto skip " + status);
        } catch (Exception error) {
            status = "安装失败(" + describe(error) + ")";
            throw error;
        }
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

    /** 触发点 C：分页器停用方法收到短剧广告“开始阻断”的原因。可在任意线程调用。 */
    static void onAdLockStart(DouyinModule module, Object pager) {
        if (!installed || !(pager instanceof View view)) {
            return;
        }
        MAIN.post(() -> {
            int position = currentItem(view);
            Integer previous = LAST_POSITION.get(view);
            Integer backAt = BACK_AT.get(view);
            if (position < 0
                    || (previous != null && position < previous)
                    || (backAt != null && backAt == position)) {
                return;
            }
            schedule(module, view, null, position, "C");
        });
    }

    /** 进程启动后的第一个 Activity 显示一次安装结果。 */
    static void onActivityResumed(Context context) {
        if (context == null || !STATUS_SHOWN.compareAndSet(false, true)) {
            return;
        }
        notice(context, "短剧广告自动跳过" + status);
    }

    private static void onItemChanged(DouyinModule module, View pager, Object aweme,
                                      String source) {
        if (pager == null) {
            if (aweme != null && isAd(aweme)) {
                notice(null, "短剧广告自动跳过失败(" + source + "找不到分页器)");
            }
            return;
        }
        int position = currentItem(pager);
        Integer previous = LAST_POSITION.put(pager, position);
        if (previous != null && position < previous) {
            BACK_AT.put(pager, position);
        } else if (previous == null || position != previous) {
            BACK_AT.remove(pager);
        }
        if (aweme == null || position < 0 || !isAd(aweme) || isForcePlayFinished(aweme)) {
            return;
        }
        if (previous != null && position < previous) {
            module.log(Log.INFO, DouyinModule.TAG,
                    "playlet ad reached by swiping back; not skipping");
            return;
        }
        schedule(module, pager, aweme, position, source);
    }

    private static void schedule(DouyinModule module, View pager, Object aweme, int position,
                                 String source) {
        if (!FeedContentTracker.skipAdsEnabled()) {
            return;
        }
        String key = System.identityHashCode(pager) + "#" + position;
        if (!PENDING.add(key)) {
            return;
        }
        module.log(Log.INFO, DouyinModule.TAG, "playlet ad at " + position
                + " via " + source + "; scheduling auto skip");
        MAIN.postDelayed(() -> attemptSkip(module, pager, aweme, position, key, 1),
                FIRST_ATTEMPT_DELAY_MS);
    }

    private static void attemptSkip(DouyinModule module, View pager, Object aweme,
                                    int position, String key, int attempt) {
        if (!pager.isAttachedToWindow()
                || currentItem(pager) != position
                || (aweme != null && isForcePlayFinished(aweme))) {
            // 用户已自己滑走、页面已关闭或广告已看完，不再处理。
            PENDING.remove(key);
            return;
        }
        if (!ImmersiveUi.claimDirectSkip()) {
            if (attempt < MAX_ATTEMPTS) {
                MAIN.postDelayed(
                        () -> attemptSkip(module, pager, aweme, position, key, attempt + 1),
                        RETRY_DELAY_MS);
            } else {
                PENDING.remove(key);
                notice(pager.getContext(), "短剧广告自动跳过失败(一直有其他翻页)");
            }
            return;
        }
        try {
            setCurrentItem.invoke(pager, position + 1, true);
        } catch (ReflectiveOperationException | RuntimeException error) {
            PENDING.remove(key);
            module.log(Log.WARN, DouyinModule.TAG, "playlet ad auto skip failed", error);
            notice(pager.getContext(), "短剧广告自动跳过失败(" + describe(error) + ")");
            return;
        }
        MAIN.postDelayed(() -> {
            PENDING.remove(key);
            if (currentItem(pager) == position) {
                notice(pager.getContext(), "短剧广告自动跳过失败(分页器没有移动)");
            } else {
                module.log(Log.INFO, DouyinModule.TAG, "playlet ad auto skipped from " + position);
                notice(pager.getContext(), "已跳过短剧广告");
            }
        }, VERIFY_DELAY_MS);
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

    private static Method findMethod(Class<?> type, String name, Class<?>... params)
            throws NoSuchMethodException {
        Method method = findMethodOrNull(type, name, params);
        if (method == null) {
            throw new NoSuchMethodException(type.getSimpleName() + "." + name);
        }
        return method;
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

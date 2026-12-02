package com.zz.douyin.hook;

import android.content.SharedPreferences;
import android.util.Log;
import android.view.MotionEvent;
import android.view.View;

import com.zz.douyin.FilterPreferences;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

/**
 * 设置页“合集自动下一集”关闭时，拦截抖音在合集视频播完后自动翻到下一集。
 *
 * <p>合集连播是抖音原生逻辑，触发组件随版本变化且多被混淆；但所有翻页（{@code setCurrentItem}、
 * 带速度的翻页、fake drag 收尾、手指松开）最终都汇入 {@code VerticalViewPager} 的
 * {@code void (int item, boolean smooth, boolean always, int velocity)}（相当于
 * {@code ViewPager.setCurrentItemInternal}；38.4.0 为 {@code LJJJIL}，39.9.0 为 {@code LJJJJ}），
 * 按签名挂钩。仅在以下条件同时成立时拦截：
 * <ul>
 *   <li>开关关闭且模块总开关开启；</li>
 *   <li>不是在分页器 {@code onTouchEvent} 里（手指滑动与模块的合成滑动都走触摸，照常放行）；</li>
 *   <li>目标是下一页；</li>
 *   <li>当前视频刚播完或已到最后一秒（{@link PlaybackState#isAtPlaybackEnd}）；</li>
 *   <li>当前作品是合集（{@code Aweme.isMixAweme()} 或 {@code mixInfo} 非空）。</li>
 * </ul>
 * 拦截时把目标改回当前页，fake drag 拖到一半的位置也会弹回，不会停在半页。
 */
final class MixAutoNextGuard {
    private static final String PAGER_CLASS =
            "com.ss.android.ugc.aweme.common.widget.VerticalViewPager";
    private static final String AWEME_CLASS = "com.ss.android.ugc.aweme.feed.model.Aweme";
    private static final long COMPLETION_WINDOW_MS = 2_500L;

    /** 分页器 onTouchEvent 的嵌套深度。只在主线程访问。 */
    private static int touchDepth;
    private static volatile SharedPreferences preferences;
    private static Method getCurrentItem;
    private static Method awemeIsMix;
    private static Field awemeMixInfo;

    private MixAutoNextGuard() {}

    static void install(DouyinModule module, ClassLoader loader, SharedPreferences settings)
            throws Exception {
        preferences = settings;
        Class<?> pager = Class.forName(PAGER_CLASS, false, loader);
        Class<?> aweme = Class.forName(AWEME_CLASS, false, loader);
        getCurrentItem = findMethodOrNull(pager, "getCurrentItem");
        awemeIsMix = findMethodOrNull(aweme, "isMixAweme");
        awemeMixInfo = findFieldOrNull(aweme, "mixInfo");
        if (getCurrentItem == null) {
            throw new NoSuchMethodException("VerticalViewPager.getCurrentItem");
        }
        if (awemeIsMix == null && awemeMixInfo == null) {
            throw new NoSuchMethodException("Aweme.isMixAweme/mixInfo");
        }

        Method onTouchEvent = pager.getDeclaredMethod("onTouchEvent", MotionEvent.class);
        module.hook(onTouchEvent)
                .setId("douyin-mix-autonext-touch")
                .setExceptionMode(DouyinModule.ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    touchDepth++;
                    try {
                        return chain.proceed();
                    } finally {
                        touchDepth--;
                    }
                });

        int funnels = 0;
        for (Method method : pager.getDeclaredMethods()) {
            Class<?>[] params = method.getParameterTypes();
            if (Modifier.isStatic(method.getModifiers())
                    || method.getReturnType() != void.class
                    || params.length != 4
                    || params[0] != int.class
                    || params[1] != boolean.class
                    || params[2] != boolean.class
                    || params[3] != int.class) {
                continue;
            }
            hookFunnel(module, method);
            funnels++;
        }
        if (funnels == 0) {
            throw new NoSuchMethodException("VerticalViewPager (int, boolean, boolean, int)");
        }
        module.log(Log.INFO, DouyinModule.TAG, "mix auto next guard hooked: funnels=" + funnels);
    }

    private static void hookFunnel(DouyinModule module, Method method) {
        module.hook(method)
                .setId("douyin-mix-autonext-funnel-" + method.getName())
                .setExceptionMode(DouyinModule.ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    if (touchDepth > 0 || mixAutoNextEnabled()) {
                        return chain.proceed();
                    }
                    View pager = (View) chain.getThisObject();
                    Object target = chain.getArgs().get(0);
                    int current = currentItem(pager);
                    if (!(target instanceof Integer item) || current < 0 || item != current + 1) {
                        return chain.proceed();
                    }
                    if (!PlaybackState.isAtPlaybackEnd(COMPLETION_WINDOW_MS)
                            || !isMix(FeedContentTracker.currentAweme(pager.getRootView()))) {
                        return chain.proceed();
                    }
                    module.log(Log.INFO, DouyinModule.TAG,
                            "mix auto next blocked: " + current + " -> " + item);
                    // 改为回到当前页：普通翻页等于不动，fake drag 拖到一半会弹回。
                    return chain.proceed(new Object[]{current, true, true, 0});
                });
    }

    /**
     * 模块自己的“播完自动下一个”在合集里是否该停住。主线程调用。
     */
    static boolean holdOnCompletion(View decor) {
        return !mixAutoNextEnabled() && isMix(FeedContentTracker.currentAweme(decor));
    }

    private static boolean mixAutoNextEnabled() {
        return !ImmersiveUi.isModuleEnabled()
                || FilterPreferences.readMixAutoNext(preferences);
    }

    private static boolean isMix(Object aweme) {
        if (aweme == null) {
            return false;
        }
        try {
            if (awemeIsMix != null && Boolean.TRUE.equals(awemeIsMix.invoke(aweme))) {
                return true;
            }
            return awemeMixInfo != null && awemeMixInfo.get(aweme) != null;
        } catch (ReflectiveOperationException | RuntimeException error) {
            return false;
        }
    }

    private static int currentItem(View pager) {
        try {
            Object value = getCurrentItem.invoke(pager);
            return value instanceof Integer number ? number : -1;
        } catch (ReflectiveOperationException | RuntimeException error) {
            return -1;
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
}

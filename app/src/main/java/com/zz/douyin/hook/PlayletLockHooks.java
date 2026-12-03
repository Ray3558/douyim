package com.zz.douyin.hook;

import android.util.Log;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import io.github.libxposed.api.XposedInterface;

/**
 * 解除短剧插播广告倒计时期间的上滑锁定。抖音 39.9.0 有两条锁定路径，分别挂钩：
 *
 * <ul>
 *   <li>对照组：{@code PlayletAdBottomPresenter} 调用
 *       {@code VerticalViewPager.LJJJJIZL("...handleBottomBar: start", true)} 停用整个分页器；</li>
 *   <li>实验组 {@code playlet_inner_block_ad_slide_opt_exp}：同一调用传 {@code false}，
 *       分页器不停用，改由 {@code InterceptMoveFrameLayout.dispatchTouchEvent}
 *       在 {@code isForcePlayFinished} 为假时吞掉上滑手势，并提示“倒计时结束后即可滑动”。</li>
 * </ul>
 *
 * <p>停用分页器的方法名经过混淆、随版本变化，因此不写死方法名：挂钩
 * {@code VerticalViewPager} 中所有 {@code void (String, boolean)} 方法（39.9.0 只有这一个），
 * 仅在原因字符串以 {@code PlayletAd} 开头、且要求停用时改为不停用。另挂未混淆的
 * {@code setDisableScroll(boolean)} 兜底，只在调用栈来自 {@code PlayletAd*} 类时放行。
 * {@code InterceptMoveFrameLayout} 由布局文件引用，类名未混淆。
 *
 * <p>分页器解锁后，内容过滤的“跳过广告”注入的滑动手势在倒计时期间也能生效。
 */
final class PlayletLockHooks {
    private static final String PAGER_CLASS =
            "com.ss.android.ugc.aweme.common.widget.VerticalViewPager";
    /** 横屏短剧的插播广告阻断；类名未混淆。 */
    private static final String LANDSCAPE_CLASS = "com.ss.android.ugc.aweme.longervideo.landscape"
            + ".commerce.presenter.LandscapeAdInterceptMovePresenter";
    private static final String GUARD_CLASS =
            "com.ss.android.ugc.aweme.playlet.pocket.InterceptMoveFrameLayout";
    /** 广告阻断相关调用方的类名前缀（PlayletAdBottomPresenter、PlayletAdBottomBarPresenter 等）。 */
    private static final String PLAYLET_AD_PREFIX = "PlayletAd";

    private static final AtomicBoolean GUARD_HOOK_REPORTED = new AtomicBoolean();

    private PlayletLockHooks() {}

    static void installPagerUnlock(DouyinModule module, ClassLoader loader) throws Exception {
        Class<?> pager = Class.forName(PAGER_CLASS, false, loader);
        int reasonHooks = 0;
        for (Method method : pager.getDeclaredMethods()) {
            Class<?>[] params = method.getParameterTypes();
            if (Modifier.isStatic(method.getModifiers())
                    || method.getReturnType() != void.class
                    || params.length != 2
                    || params[0] != String.class
                    || params[1] != boolean.class) {
                continue;
            }
            hookReasonLock(module, method);
            reasonHooks++;
        }

        boolean fallback = false;
        try {
            Method setDisableScroll = pager.getDeclaredMethod("setDisableScroll", boolean.class);
            hookDisableScroll(module, setDisableScroll);
            fallback = true;
        } catch (NoSuchMethodException ignored) {
            // 旧版本可能没有该方法，只靠上面的原因字符串钩子。
        }

        if (reasonHooks == 0 && !fallback) {
            throw new NoSuchMethodException("no pager lock method found");
        }
        module.log(Log.INFO, DouyinModule.TAG, "playlet pager unlock hooked: reason="
                + reasonHooks + ", setDisableScroll=" + fallback);
    }

    private static void hookReasonLock(DouyinModule module, Method method) {
        module.hook(method)
                .setId("douyin-playlet-ad-unlock-" + method.getName())
                .setExceptionMode(DouyinModule.ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    if (!ImmersiveUi.isModuleEnabled()) {
                        return chain.proceed();
                    }
                    Object reason = chain.getArgs().get(0);
                    if (isAdLockStart(reason)) {
                        // 实验组这里传 false，但同样代表广告开始阻断，转给自动跳过。
                        PlayletAdSkipper.onAdLockStart(module, chain.getThisObject());
                    }
                    if (Boolean.TRUE.equals(chain.getArgs().get(1))
                            && (startsWithPlayletAd(reason) || calledFromPlayletAd())) {
                        module.log(Log.INFO, DouyinModule.TAG, "playlet ad lock bypassed: "
                                + method.getName() + " " + reason);
                        return chain.proceed(new Object[]{reason, false});
                    }
                    return chain.proceed();
                });
    }

    private static void hookDisableScroll(DouyinModule module, Method method) {
        module.hook(method)
                .setId("douyin-playlet-ad-unlock-disable-scroll")
                .setExceptionMode(DouyinModule.ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    if (ImmersiveUi.isModuleEnabled()
                            && Boolean.TRUE.equals(chain.getArgs().get(0))
                            && calledFromPlayletAd()) {
                        module.log(Log.INFO, DouyinModule.TAG,
                                "playlet ad lock bypassed: setDisableScroll");
                        return chain.proceed(new Object[]{false});
                    }
                    return chain.proceed();
                });
    }

    /** 39.9.0 为 "PlayletAdBottomPresenter#handleBottomBar: start"。 */
    private static boolean isAdLockStart(Object reason) {
        return startsWithPlayletAd(reason) && ((String) reason).endsWith(": start");
    }

    private static boolean startsWithPlayletAd(Object reason) {
        return reason instanceof String && ((String) reason).startsWith(PLAYLET_AD_PREFIX);
    }

    /** 只在要求停用分页器时调用，频率很低，可以承担取调用栈的开销。 */
    private static boolean calledFromPlayletAd() {
        for (StackTraceElement frame : new Throwable().getStackTrace()) {
            String className = frame.getClassName();
            int dot = className.lastIndexOf('.');
            if (className.startsWith(PLAYLET_AD_PREFIX, dot + 1)) {
                return true;
            }
        }
        return false;
    }

    /**
     * {@code InterceptMoveFrameLayout} 只为阻断广告上滑而存在：非广告内容时它本来就直接调用
     * {@code super.dispatchTouchEvent}。这里一律改走 {@code ViewGroup.dispatchTouchEvent}，
     * 相当于把它当成普通 FrameLayout，不依赖任何混淆字段。
     */
    /**
     * 横屏短剧：{@code LandscapeAdInterceptMovePresenter} 在广告倒计时期间用自己的
     * {@code (boolean)} 设置方法（38.4.0 为 {@code LLLIIIL}）同时做两件事：置位标记让触摸监听
     * 返回 true 吞掉整个手势（并提示“倒计时结束后即可滑动”），以及经 LiveData 调用
     * {@code ViewPager2.setUserInputEnabled(false)}。把这个方法的参数改成 {@code false}，两层都不生效。
     *
     * <p>优先只挂该类自己新增的 {@code void (boolean)} 方法，避开覆写父类的回调
     * （38.4.0 的 {@code LLLFF(boolean)} 是基类的可见性回调）；找不到时才退回全部此类方法。
     */
    static void installLandscapeUnlock(DouyinModule module, ClassLoader loader) throws Exception {
        Class<?> presenter = Class.forName(LANDSCAPE_CLASS, false, loader);
        List<Method> own = new ArrayList<>();
        List<Method> all = new ArrayList<>();
        for (Method method : presenter.getDeclaredMethods()) {
            Class<?>[] params = method.getParameterTypes();
            if (Modifier.isStatic(method.getModifiers())
                    || method.getReturnType() != void.class
                    || params.length != 1
                    || params[0] != boolean.class) {
                continue;
            }
            all.add(method);
            if (!overridesSuperclass(presenter, method)) {
                own.add(method);
            }
        }
        List<Method> targets = own.isEmpty() ? all : own;
        if (targets.isEmpty()) {
            throw new NoSuchMethodException("LandscapeAdInterceptMovePresenter (boolean)");
        }
        for (Method method : targets) {
            module.hook(method)
                    .setId("douyin-playlet-landscape-unlock-" + method.getName())
                    .setExceptionMode(DouyinModule.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        if (ImmersiveUi.isModuleEnabled()
                                && Boolean.TRUE.equals(chain.getArgs().get(0))) {
                            module.log(Log.INFO, DouyinModule.TAG,
                                    "playlet landscape ad lock bypassed: " + method.getName());
                            PlayletAdSkipper.onLandscapeAdLock(module, chain.getThisObject());
                            return chain.proceed(new Object[]{false});
                        }
                        return chain.proceed();
                    });
        }
        module.log(Log.INFO, DouyinModule.TAG, "playlet landscape unlock hooked: "
                + targets.size() + (own.isEmpty() ? " (incl. overrides)" : ""));
    }

    private static boolean overridesSuperclass(Class<?> type, Method method) {
        for (Class<?> current = type.getSuperclass(); current != null;
             current = current.getSuperclass()) {
            try {
                current.getDeclaredMethod(method.getName(), method.getParameterTypes());
                return true;
            } catch (NoSuchMethodException ignored) {
                // 继续往上找。
            }
        }
        return false;
    }

    static void installSwipeGuardBypass(DouyinModule module, ClassLoader loader) throws Exception {
        Class<?> layout = Class.forName(GUARD_CLASS, false, loader);
        Method dispatch = layout.getDeclaredMethod("dispatchTouchEvent", MotionEvent.class);
        XposedInterface.Invoker<?, Method> superDispatch = module.getInvoker(
                ViewGroup.class.getDeclaredMethod("dispatchTouchEvent", MotionEvent.class));
        module.hook(dispatch)
                .setId("douyin-playlet-swipe-guard-bypass")
                .setExceptionMode(DouyinModule.ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    if (!ImmersiveUi.isModuleEnabled()) {
                        // 总开关关闭时恢复抖音原有的上滑拦截。
                        return chain.proceed();
                    }
                    View view = (View) chain.getThisObject();
                    if (GUARD_HOOK_REPORTED.compareAndSet(false, true)) {
                        module.log(Log.INFO, DouyinModule.TAG, "playlet swipe guard hook active");
                    }
                    MotionEvent event = (MotionEvent) chain.getArgs().get(0);
                    return superDispatch.invokeSpecial(view, event);
                });
    }
}

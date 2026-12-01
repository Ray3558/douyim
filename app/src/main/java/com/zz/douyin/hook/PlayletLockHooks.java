package com.zz.douyin.hook;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Toast;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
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
 * <p>诊断：每次启动抖音时以 Toast 显示抖音版本与两个钩子的安装结果，钩子首次生效时也各提示一次，
 * 方便在没有 adb 的情况下确认模块是否生效。
 */
final class PlayletLockHooks {
    private static final String PAGER_CLASS =
            "com.ss.android.ugc.aweme.common.widget.VerticalViewPager";
    private static final String GUARD_CLASS =
            "com.ss.android.ugc.aweme.playlet.pocket.InterceptMoveFrameLayout";
    /** 广告阻断相关调用方的类名前缀（PlayletAdBottomPresenter、PlayletAdBottomBarPresenter 等）。 */
    private static final String PLAYLET_AD_PREFIX = "PlayletAd";
    private static final String NOTICE_PREFIX = "抖仙人：";

    private static final AtomicBoolean STATUS_SHOWN = new AtomicBoolean();
    private static final AtomicBoolean PAGER_UNLOCK_REPORTED = new AtomicBoolean();
    private static final AtomicBoolean GUARD_HOOK_REPORTED = new AtomicBoolean();

    private static volatile String pagerStatus = "未安装";
    private static volatile String guardStatus = "未安装";

    private PlayletLockHooks() {}

    static void installPagerUnlock(DouyinModule module, ClassLoader loader) throws Exception {
        try {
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
            pagerStatus = "已安装(" + reasonHooks + (fallback ? "+1" : "") + ")";
        } catch (Exception error) {
            pagerStatus = "失败(" + error.getClass().getSimpleName() + ")";
            throw error;
        }
    }

    private static void hookReasonLock(DouyinModule module, Method method) {
        module.hook(method)
                .setId("douyin-playlet-ad-unlock-" + method.getName())
                .setExceptionMode(DouyinModule.ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object reason = chain.getArgs().get(0);
                    if (Boolean.TRUE.equals(chain.getArgs().get(1))
                            && (startsWithPlayletAd(reason) || calledFromPlayletAd())) {
                        reportPagerUnlock(module, chain.getThisObject(),
                                method.getName() + " " + reason);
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
                    if (Boolean.TRUE.equals(chain.getArgs().get(0)) && calledFromPlayletAd()) {
                        reportPagerUnlock(module, chain.getThisObject(), "setDisableScroll");
                        return chain.proceed(new Object[]{false});
                    }
                    return chain.proceed();
                });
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

    private static void reportPagerUnlock(DouyinModule module, Object pager, String detail) {
        module.log(Log.INFO, DouyinModule.TAG, "playlet ad lock bypassed: " + detail);
        if (pager instanceof View && PAGER_UNLOCK_REPORTED.compareAndSet(false, true)) {
            notice(((View) pager).getContext(), "已解除短剧广告分页锁");
        }
    }

    /**
     * {@code InterceptMoveFrameLayout} 只为阻断广告上滑而存在：非广告内容时它本来就直接调用
     * {@code super.dispatchTouchEvent}。这里一律改走 {@code ViewGroup.dispatchTouchEvent}，
     * 相当于把它当成普通 FrameLayout，不依赖任何混淆字段。
     */
    static void installSwipeGuardBypass(DouyinModule module, ClassLoader loader) throws Exception {
        try {
            Class<?> layout = Class.forName(GUARD_CLASS, false, loader);
            Method dispatch = layout.getDeclaredMethod("dispatchTouchEvent", MotionEvent.class);
            XposedInterface.Invoker<?, Method> superDispatch = module.getInvoker(
                    ViewGroup.class.getDeclaredMethod("dispatchTouchEvent", MotionEvent.class));
            module.hook(dispatch)
                    .setId("douyin-playlet-swipe-guard-bypass")
                    .setExceptionMode(DouyinModule.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        View view = (View) chain.getThisObject();
                        if (GUARD_HOOK_REPORTED.compareAndSet(false, true)) {
                            module.log(Log.INFO, DouyinModule.TAG,
                                    "playlet swipe guard hook active");
                            notice(view.getContext(), "已接管短剧上滑拦截");
                        }
                        return superDispatch.invokeSpecial(view, chain.getArgs().get(0));
                    });
            guardStatus = "已安装";
        } catch (Exception error) {
            guardStatus = "失败(" + error.getClass().getSimpleName() + ")";
            throw error;
        }
    }

    /** 每次进程启动后的第一个 Activity 显示一次安装结果。 */
    static void onActivityResumed(Context context) {
        if (context == null || !STATUS_SHOWN.compareAndSet(false, true)) {
            return;
        }
        notice(context, "抖音" + douyinVersion(context)
                + " 分页锁" + pagerStatus + " 上滑拦截" + guardStatus);
    }

    private static String douyinVersion(Context context) {
        try {
            return context.getPackageManager()
                    .getPackageInfo(context.getPackageName(), 0).versionName;
        } catch (Exception error) {
            return "?";
        }
    }

    private static void notice(Context context, String text) {
        Context app = context.getApplicationContext();
        Context target = app != null ? app : context;
        new Handler(Looper.getMainLooper()).post(() ->
                Toast.makeText(target, NOTICE_PREFIX + text, Toast.LENGTH_LONG).show());
    }
}

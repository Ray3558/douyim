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
 * <p>{@code LJJJJIZL} 是混淆名，仅在 39.9.0 确认过；{@code InterceptMoveFrameLayout}
 * 由布局文件引用，类名未混淆。
 *
 * <p>诊断：每次启动抖音时以 Toast 显示两个钩子的安装结果，钩子首次生效时也各提示一次，
 * 方便在没有 adb 的情况下确认模块是否生效。
 */
final class PlayletLockHooks {
    private static final String START_REASON = "PlayletAdBottomPresenter#handleBottomBar: start";
    private static final String NOTICE_PREFIX = "抖仙人：";

    private static final AtomicBoolean STATUS_SHOWN = new AtomicBoolean();
    private static final AtomicBoolean PAGER_UNLOCK_REPORTED = new AtomicBoolean();
    private static final AtomicBoolean GUARD_HOOK_REPORTED = new AtomicBoolean();

    private static volatile String pagerStatus = "未安装";
    private static volatile String guardStatus = "未安装";

    private PlayletLockHooks() {}

    static void installPagerUnlock(DouyinModule module, ClassLoader loader) throws Exception {
        try {
            Class<?> pager = Class.forName(
                    "com.ss.android.ugc.aweme.common.widget.VerticalViewPager", false, loader);
            Method lock = pager.getDeclaredMethod("LJJJJIZL", String.class, boolean.class);
            module.hook(lock)
                    .setId("douyin-playlet-ad-unlock")
                    .setExceptionMode(DouyinModule.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object reason = chain.getArgs().get(0);
                        if (START_REASON.equals(reason)
                                && Boolean.TRUE.equals(chain.getArgs().get(1))) {
                            module.log(Log.INFO, DouyinModule.TAG, "playlet ad lock bypassed");
                            if (PAGER_UNLOCK_REPORTED.compareAndSet(false, true)) {
                                notice(((View) chain.getThisObject()).getContext(),
                                        "已解除短剧广告分页锁");
                            }
                            return chain.proceed(new Object[]{reason, false});
                        }
                        return chain.proceed();
                    });
            pagerStatus = "已安装";
        } catch (Exception error) {
            pagerStatus = "失败(" + error.getClass().getSimpleName() + ")";
            throw error;
        }
    }

    /**
     * {@code InterceptMoveFrameLayout} 只为阻断广告上滑而存在：非广告内容时它本来就直接调用
     * {@code super.dispatchTouchEvent}。这里一律改走 {@code ViewGroup.dispatchTouchEvent}，
     * 相当于把它当成普通 FrameLayout，不依赖任何混淆字段。
     */
    static void installSwipeGuardBypass(DouyinModule module, ClassLoader loader) throws Exception {
        try {
            Class<?> layout = Class.forName(
                    "com.ss.android.ugc.aweme.playlet.pocket.InterceptMoveFrameLayout",
                    false, loader);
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
        notice(context, "短剧解锁 分页锁" + pagerStatus + "，上滑拦截" + guardStatus);
    }

    private static void notice(Context context, String text) {
        Context app = context.getApplicationContext();
        Context target = app != null ? app : context;
        new Handler(Looper.getMainLooper()).post(() ->
                Toast.makeText(target, NOTICE_PREFIX + text, Toast.LENGTH_LONG).show());
    }
}

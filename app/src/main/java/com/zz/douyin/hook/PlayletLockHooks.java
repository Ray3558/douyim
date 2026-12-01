package com.zz.douyin.hook;

import android.util.Log;
import android.view.MotionEvent;
import android.view.ViewGroup;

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
 */
final class PlayletLockHooks {
    private static final String START_REASON = "PlayletAdBottomPresenter#handleBottomBar: start";
    private static final AtomicBoolean GUARD_HOOK_REPORTED = new AtomicBoolean();

    private PlayletLockHooks() {}

    static void installPagerUnlock(DouyinModule module, ClassLoader loader) throws Exception {
        Class<?> pager = Class.forName(
                "com.ss.android.ugc.aweme.common.widget.VerticalViewPager", false, loader);
        Method lock = pager.getDeclaredMethod("LJJJJIZL", String.class, boolean.class);
        module.hook(lock)
                .setId("douyin-playlet-ad-unlock")
                .setExceptionMode(DouyinModule.ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object reason = chain.getArgs().get(0);
                    if (START_REASON.equals(reason) && Boolean.TRUE.equals(chain.getArgs().get(1))) {
                        module.log(Log.INFO, DouyinModule.TAG, "playlet ad lock bypassed");
                        return chain.proceed(new Object[]{reason, false});
                    }
                    return chain.proceed();
                });
    }

    /**
     * {@code InterceptMoveFrameLayout} 只为阻断广告上滑而存在：非广告内容时它本来就直接调用
     * {@code super.dispatchTouchEvent}。这里一律改走 {@code ViewGroup.dispatchTouchEvent}，
     * 相当于把它当成普通 FrameLayout，不依赖任何混淆字段。
     */
    static void installSwipeGuardBypass(DouyinModule module, ClassLoader loader) throws Exception {
        Class<?> layout = Class.forName(
                "com.ss.android.ugc.aweme.playlet.pocket.InterceptMoveFrameLayout", false, loader);
        Method dispatch = layout.getDeclaredMethod("dispatchTouchEvent", MotionEvent.class);
        XposedInterface.Invoker<?, Method> superDispatch = module.getInvoker(
                ViewGroup.class.getDeclaredMethod("dispatchTouchEvent", MotionEvent.class));
        module.hook(dispatch)
                .setId("douyin-playlet-swipe-guard-bypass")
                .setExceptionMode(DouyinModule.ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    if (GUARD_HOOK_REPORTED.compareAndSet(false, true)) {
                        module.log(Log.INFO, DouyinModule.TAG, "playlet swipe guard hook active");
                    }
                    return superDispatch.invokeSpecial(
                            chain.getThisObject(), chain.getArgs().get(0));
                });
    }
}

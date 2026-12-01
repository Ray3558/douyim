package com.zz.douyin.hook;

import android.util.Log;

import java.lang.reflect.Method;

/**
 * 解除短剧插播广告倒计时期间的上滑锁定。
 *
 * <p>{@code PlayletAdBottomPresenter} 在广告开始强制观看时，调用
 * {@code VerticalViewPager.LJJJJIZL(String, boolean)} 停用滑动。这里只把该处
 * “开始锁定”的调用改为 {@code false}，其他调用原样放行。
 *
 * <p>方法名经过混淆，仅在抖音 39.9.0 确认过签名与调用原因字符串，其他版本需重新查找。
 */
final class PlayletLockHooks {
    private PlayletLockHooks() {}

    static void install(DouyinModule module, ClassLoader loader) throws Exception {
        Class<?> pager = Class.forName(
                "com.ss.android.ugc.aweme.common.widget.VerticalViewPager", false, loader);
        Method lock = pager.getDeclaredMethod("LJJJJIZL", String.class, boolean.class);
        module.hook(lock)
                .setId("douyin-playlet-ad-unlock")
                .setExceptionMode(DouyinModule.ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object reason = chain.getArgs().get(0);
                    if ("PlayletAdBottomPresenter#handleBottomBar: start".equals(reason)) {
                        Log.i(DouyinModule.TAG, "playlet ad lock bypassed");
                        return chain.proceed(new Object[]{reason, false});
                    }
                    return chain.proceed();
                });
    }
}

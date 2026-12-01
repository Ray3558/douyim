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
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 短剧页插播广告自动跳过。
 *
 * <p>内容过滤的通用“跳过广告”依赖信息流面板定位当前作品并注入滑动手势，在短剧页不一定能取到。
 * 短剧页每次切换作品都会调用 {@code InterceptMoveFrameLayout} 唯一一个以 {@code Aweme}
 * 为参数的方法（39.9.0 为 {@code LIZIZ(Aweme)}）交给它当前作品，这里在该方法之后判断：
 * 是广告且尚未看完强制时长，就直接对分页器调用 {@code setCurrentItem(当前 + 1, true)}。
 * {@code setCurrentItem} 不受分页器停用标记影响；{@code Aweme.getAd()}、
 * {@code adPlayletExtraInfo}、{@code isForcePlayFinished} 都是未混淆的名称。
 *
 * <p>受模块总开关与内容过滤“跳过广告”控制；用户往回滑到广告时不跳，
 * 以便仍能滑回上一集。每次跳过以 Toast 提示，失败时也提示原因。
 */
final class PlayletAdSkipper {
    private static final String LAYOUT_CLASS =
            "com.ss.android.ugc.aweme.playlet.pocket.InterceptMoveFrameLayout";
    private static final String PAGER_CLASS =
            "com.ss.android.ugc.aweme.common.widget.VerticalViewPager";
    private static final String AWEME_CLASS = "com.ss.android.ugc.aweme.feed.model.Aweme";
    private static final String NOTICE_PREFIX = "抖仙人：";

    private static final long FIRST_ATTEMPT_DELAY_MS = 350L;
    private static final long RETRY_DELAY_MS = 500L;
    private static final int MAX_ATTEMPTS = 8;
    private static final long VERIFY_DELAY_MS = 700L;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    /** 每个分页器上一次绑定的位置，用来判断用户是不是往回滑。只在主线程访问。 */
    private static final Map<View, Integer> LAST_POSITION = new WeakHashMap<>();
    /** 正在处理的广告作品，避免同一作品重复绑定时重复翻页；处理结束即移除。只在主线程访问。 */
    private static final Map<Object, Boolean> SCHEDULED = new WeakHashMap<>();
    private static final AtomicBoolean STATUS_SHOWN = new AtomicBoolean();

    private static Class<?> pagerClass;
    private static Field layoutPagerField;
    private static Method getCurrentItem;
    private static Method setCurrentItem;
    private static Method awemeGetAd;
    private static Field playletInfoField;
    private static volatile String installError;

    private PlayletAdSkipper() {}

    static void install(DouyinModule module, ClassLoader loader) throws Exception {
        try {
            Class<?> layout = Class.forName(LAYOUT_CLASS, false, loader);
            pagerClass = Class.forName(PAGER_CLASS, false, loader);
            Class<?> awemeClass = Class.forName(AWEME_CLASS, false, loader);

            for (Field field : layout.getDeclaredFields()) {
                if (!Modifier.isStatic(field.getModifiers())
                        && pagerClass.isAssignableFrom(field.getType())) {
                    field.setAccessible(true);
                    layoutPagerField = field;
                    break;
                }
            }
            getCurrentItem = pagerClass.getMethod("getCurrentItem");
            setCurrentItem = pagerClass.getMethod("setCurrentItem", int.class, boolean.class);
            awemeGetAd = awemeClass.getMethod("getAd");
            playletInfoField = awemeClass.getDeclaredField("adPlayletExtraInfo");
            playletInfoField.setAccessible(true);

            int hooked = 0;
            for (Method method : layout.getDeclaredMethods()) {
                Class<?>[] params = method.getParameterTypes();
                if (Modifier.isStatic(method.getModifiers())
                        || params.length != 1
                        || params[0] != awemeClass) {
                    continue;
                }
                module.hook(method)
                        .setId("douyin-playlet-ad-autoskip-" + method.getName())
                        .setExceptionMode(DouyinModule.ExceptionMode.PROTECTIVE)
                        .intercept(chain -> {
                            Object result = chain.proceed();
                            onItemBound(module, (View) chain.getThisObject(),
                                    chain.getArgs().get(0));
                            return result;
                        });
                hooked++;
            }
            if (hooked == 0) {
                throw new NoSuchMethodException("InterceptMoveFrameLayout has no (Aweme) binder");
            }
            module.log(Log.INFO, DouyinModule.TAG, "playlet ad auto skip hooked: binders="
                    + hooked + ", pagerField=" + (layoutPagerField != null));
        } catch (Exception error) {
            installError = error.getClass().getSimpleName();
            throw error;
        }
    }

    /** 安装失败时，在进程启动后的第一个 Activity 提示一次。 */
    static void onActivityResumed(Context context) {
        String error = installError;
        if (error == null || context == null || !STATUS_SHOWN.compareAndSet(false, true)) {
            return;
        }
        notice(context, "短剧广告自动跳过安装失败(" + error + ")");
    }

    private static void onItemBound(DouyinModule module, View layout, Object aweme) {
        View pager = resolvePager(layout);
        if (pager == null) {
            if (aweme != null && isAd(aweme)) {
                notice(layout.getContext(), "短剧广告自动跳过失败(找不到分页器)");
            }
            return;
        }
        int position = currentItem(pager);
        Integer previous = LAST_POSITION.put(pager, position);
        if (aweme == null || position < 0 || !isAd(aweme) || isForcePlayFinished(aweme)) {
            return;
        }
        if (!FeedContentTracker.skipAdsEnabled()) {
            return;
        }
        if (previous != null && position < previous) {
            module.log(Log.INFO, DouyinModule.TAG,
                    "playlet ad reached by swiping back; not skipping");
            return;
        }
        if (SCHEDULED.put(aweme, Boolean.TRUE) != null) {
            return;
        }
        module.log(Log.INFO, DouyinModule.TAG, "playlet ad bound at " + position
                + "; scheduling auto skip");
        MAIN.postDelayed(() -> attemptSkip(module, pager, aweme, position, 1),
                FIRST_ATTEMPT_DELAY_MS);
    }

    private static void attemptSkip(
            DouyinModule module,
            View pager,
            Object aweme,
            int position,
            int attempt
    ) {
        if (!pager.isAttachedToWindow()
                || currentItem(pager) != position
                || isForcePlayFinished(aweme)) {
            // 用户已自己滑走、页面已关闭或广告已看完，不再处理。
            SCHEDULED.remove(aweme);
            return;
        }
        if (!ImmersiveUi.claimDirectSkip()) {
            if (attempt < MAX_ATTEMPTS) {
                MAIN.postDelayed(() -> attemptSkip(module, pager, aweme, position, attempt + 1),
                        RETRY_DELAY_MS);
            } else {
                SCHEDULED.remove(aweme);
                notice(pager.getContext(), "短剧广告自动跳过失败(一直有其他翻页)");
            }
            return;
        }
        try {
            setCurrentItem.invoke(pager, position + 1, true);
        } catch (ReflectiveOperationException | RuntimeException error) {
            SCHEDULED.remove(aweme);
            module.log(Log.WARN, DouyinModule.TAG, "playlet ad auto skip failed", error);
            notice(pager.getContext(), "短剧广告自动跳过失败(" + rootName(error) + ")");
            return;
        }
        MAIN.postDelayed(() -> {
            SCHEDULED.remove(aweme);
            if (currentItem(pager) == position) {
                notice(pager.getContext(), "短剧广告自动跳过失败(分页器没有移动)");
            } else {
                module.log(Log.INFO, DouyinModule.TAG, "playlet ad auto skipped from " + position);
                notice(pager.getContext(), "已跳过短剧广告");
            }
        }, VERIFY_DELAY_MS);
    }

    private static View resolvePager(View layout) {
        Field field = layoutPagerField;
        if (field != null) {
            try {
                Object value = field.get(layout);
                if (value instanceof View view && view.isAttachedToWindow()) {
                    return view;
                }
            } catch (IllegalAccessException ignored) {
                // 退回到在子视图里找。
            }
        }
        return findPager(layout);
    }

    private static View findPager(View node) {
        if (pagerClass != null && pagerClass.isInstance(node)) {
            return node;
        }
        if (node instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                View found = findPager(group.getChildAt(i));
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
            return Boolean.TRUE.equals(awemeGetAd.invoke(aweme));
        } catch (ReflectiveOperationException | RuntimeException error) {
            return false;
        }
    }

    private static boolean isForcePlayFinished(Object aweme) {
        try {
            Object info = playletInfoField.get(aweme);
            if (info == null) {
                return false;
            }
            Field finished = info.getClass().getDeclaredField("isForcePlayFinished");
            finished.setAccessible(true);
            return finished.getBoolean(info);
        } catch (ReflectiveOperationException | RuntimeException error) {
            return false;
        }
    }

    private static String rootName(Throwable error) {
        Throwable cause = error;
        while (cause.getCause() != null && cause.getCause() != cause) {
            cause = cause.getCause();
        }
        return cause.getClass().getSimpleName();
    }

    private static void notice(Context context, String text) {
        Context app = context.getApplicationContext();
        Context target = app != null ? app : context;
        MAIN.post(() -> Toast.makeText(target, NOTICE_PREFIX + text, Toast.LENGTH_SHORT).show());
    }
}

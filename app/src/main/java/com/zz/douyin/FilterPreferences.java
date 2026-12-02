package com.zz.douyin;

import android.content.SharedPreferences;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

public final class FilterPreferences {
    public static final String NAME = "content_filter";
    public static final String KEY_MODULE_ENABLED = "module_enabled";
    public static final String KEY_BLOCK_DOUBLE_TAP = "block_double_tap";
    public static final String KEY_IMMERSIVE_ENABLED = "immersive_enabled";
    public static final String KEY_SKIP_ADS = "skip_ads";
    public static final String KEY_SKIP_IMAGES = "skip_images";
    public static final String KEY_SKIP_LIVES = "skip_lives";
    public static final String KEY_SKIP_VIDEOS = "skip_videos";
    public static final String KEY_VIDEO_KEYWORDS = "video_keywords";
    public static final String KEY_SHOW_DANMAKU = "show_danmaku";
    public static final String KEY_DOUBLE_TAP_COMMENTS = "double_tap_comments";
    public static final String KEY_VIDEO_QUALITY = "video_quality";
    /** 视频播放结束（或循环回到开头）时自动滑到下一个。 */
    public static final String KEY_AUTO_NEXT_ON_COMPLETE = "auto_next_on_complete";
    /** 合集视频播完后自动翻到下一集（抖音原生连播与模块的“播完自动下一个”）。 */
    public static final String KEY_MIX_AUTO_NEXT = "mix_auto_next";
    /** 短剧页插播广告自动翻到下一集，独立于信息流的“广告”跳过。 */
    public static final String KEY_PLAYLET_AUTO_SKIP = "playlet_auto_skip";
    /** 短剧广告自动跳过成功时提示。 */
    public static final String KEY_NOTIFY_PLAYLET_SKIP_SUCCESS = "notify_playlet_skip_success";
    /** 短剧广告自动跳过失败、或钩子安装失败时提示。 */
    public static final String KEY_NOTIFY_PLAYLET_SKIP_FAILURE = "notify_playlet_skip_failure";
    /** 每次启动抖音时提示短剧广告自动跳过的就绪状态。 */
    public static final String KEY_NOTIFY_PLAYLET_STATUS = "notify_playlet_status";

    /** 清晰度选项：跟随抖音自动调整。 */
    public static final String QUALITY_AUTO = "auto";
    /** 清晰度选项：始终选择可用档位中最高的。 */
    public static final String QUALITY_MAX = "max";
    public static final String DEFAULT_VIDEO_QUALITY = QUALITY_AUTO;

    public static final boolean DEFAULT_SKIP_ADS = true;
    public static final boolean DEFAULT_SKIP_IMAGES = true;
    public static final boolean DEFAULT_SKIP_LIVES = true;
    public static final boolean DEFAULT_SKIP_VIDEOS = false;
    public static final boolean DEFAULT_SHOW_DANMAKU = false;
    public static final boolean DEFAULT_DOUBLE_TAP_COMMENTS = false;
    public static final boolean DEFAULT_AUTO_NEXT_ON_COMPLETE = true;
    public static final boolean DEFAULT_MIX_AUTO_NEXT = true;
    public static final boolean DEFAULT_PLAYLET_AUTO_SKIP = true;
    public static final boolean DEFAULT_NOTIFY_PLAYLET_SKIP_SUCCESS = false;
    public static final boolean DEFAULT_NOTIFY_PLAYLET_SKIP_FAILURE = true;
    public static final boolean DEFAULT_NOTIFY_PLAYLET_STATUS = false;

    private FilterPreferences() {
    }

    public static boolean readAutoNextOnComplete(SharedPreferences preferences) {
        return readBoolean(preferences, KEY_AUTO_NEXT_ON_COMPLETE, DEFAULT_AUTO_NEXT_ON_COMPLETE);
    }

    public static boolean readMixAutoNext(SharedPreferences preferences) {
        return readBoolean(preferences, KEY_MIX_AUTO_NEXT, DEFAULT_MIX_AUTO_NEXT);
    }

    public static boolean readPlayletAutoSkip(SharedPreferences preferences) {
        return readBoolean(preferences, KEY_PLAYLET_AUTO_SKIP, DEFAULT_PLAYLET_AUTO_SKIP);
    }

    public static boolean readNotifyPlayletSkipSuccess(SharedPreferences preferences) {
        return readBoolean(preferences, KEY_NOTIFY_PLAYLET_SKIP_SUCCESS,
                DEFAULT_NOTIFY_PLAYLET_SKIP_SUCCESS);
    }

    public static boolean readNotifyPlayletSkipFailure(SharedPreferences preferences) {
        return readBoolean(preferences, KEY_NOTIFY_PLAYLET_SKIP_FAILURE,
                DEFAULT_NOTIFY_PLAYLET_SKIP_FAILURE);
    }

    public static boolean readNotifyPlayletStatus(SharedPreferences preferences) {
        return readBoolean(preferences, KEY_NOTIFY_PLAYLET_STATUS, DEFAULT_NOTIFY_PLAYLET_STATUS);
    }

    private static boolean readBoolean(SharedPreferences preferences, String key, boolean fallback) {
        if (preferences == null) {
            return fallback;
        }
        try {
            return preferences.getBoolean(key, fallback);
        } catch (RuntimeException error) {
            // 远程偏好的服务连接断开时退回默认值。
            return fallback;
        }
    }

    public static boolean readModuleEnabled(SharedPreferences preferences) {
        return preferences == null || preferences.getBoolean(KEY_MODULE_ENABLED, true);
    }

    public static boolean readBlockDoubleTap(SharedPreferences preferences) {
        return preferences != null && preferences.getBoolean(KEY_BLOCK_DOUBLE_TAP, false);
    }

    public static boolean readImmersiveEnabled(SharedPreferences preferences) {
        return preferences == null || preferences.getBoolean(KEY_IMMERSIVE_ENABLED, true);
    }

    public static Values defaults() {
        return new Values(
                DEFAULT_SKIP_ADS,
                DEFAULT_SKIP_IMAGES,
                DEFAULT_SKIP_LIVES,
                DEFAULT_SKIP_VIDEOS,
                ""
        );
    }

    public static Values read(SharedPreferences preferences) {
        if (preferences == null) {
            return defaults();
        }
        return new Values(
                preferences.getBoolean(KEY_SKIP_ADS, DEFAULT_SKIP_ADS),
                preferences.getBoolean(KEY_SKIP_IMAGES, DEFAULT_SKIP_IMAGES),
                preferences.getBoolean(KEY_SKIP_LIVES, DEFAULT_SKIP_LIVES),
                preferences.getBoolean(KEY_SKIP_VIDEOS, DEFAULT_SKIP_VIDEOS),
                preferences.getString(KEY_VIDEO_KEYWORDS, "")
        );
    }

    public static boolean readShowDanmaku(SharedPreferences preferences) {
        return preferences == null
                ? DEFAULT_SHOW_DANMAKU
                : preferences.getBoolean(KEY_SHOW_DANMAKU, DEFAULT_SHOW_DANMAKU);
    }

    public static boolean readDoubleTapComments(SharedPreferences preferences) {
        return preferences != null
                && preferences.getBoolean(
                KEY_DOUBLE_TAP_COMMENTS,
                DEFAULT_DOUBLE_TAP_COMMENTS
        );
    }

    public static String readVideoQuality(SharedPreferences preferences) {
        if (preferences == null) {
            return DEFAULT_VIDEO_QUALITY;
        }
        String value = preferences.getString(KEY_VIDEO_QUALITY, DEFAULT_VIDEO_QUALITY);
        return isKnownQuality(value) ? value : DEFAULT_VIDEO_QUALITY;
    }

    private static boolean isKnownQuality(String value) {
        if (value == null) {
            return false;
        }
        if (QUALITY_AUTO.equals(value) || QUALITY_MAX.equals(value)) {
            return true;
        }
        try {
            int height = Integer.parseInt(value);
            return height >= 144 && height <= 8640;
        } catch (NumberFormatException ignored) {
            return false;
        }
    }

    public static final class Values {
        public final boolean skipAds;
        public final boolean skipImages;
        public final boolean skipLives;
        public final boolean skipVideos;
        public final String keywordText;
        private final List<String> keywords;

        public Values(
                boolean skipAds,
                boolean skipImages,
                boolean skipLives,
                boolean skipVideos,
                String keywordText
        ) {
            this.skipAds = skipAds;
            this.skipImages = skipImages;
            this.skipLives = skipLives;
            this.skipVideos = skipVideos;
            this.keywordText = keywordText == null ? "" : keywordText;
            this.keywords = parseKeywords(this.keywordText);
        }

        public List<String> keywords() {
            return keywords;
        }

        public String matchingVideoKeyword(String title, String description) {
            if (keywords.isEmpty()) {
                return null;
            }
            String searchable = safeLower(title) + "\n" + safeLower(description);
            for (String keyword : keywords) {
                if (searchable.contains(safeLower(keyword))) {
                    return keyword;
                }
            }
            return null;
        }

        private static List<String> parseKeywords(String raw) {
            if (raw == null || raw.trim().isEmpty()) {
                return Collections.emptyList();
            }
            Set<String> unique = new LinkedHashSet<>();
            for (String part : raw.split("[\\r\\n,，;；]+")) {
                String keyword = part.trim();
                if (!keyword.isEmpty()) {
                    unique.add(keyword);
                }
            }
            return unique.isEmpty()
                    ? Collections.emptyList()
                    : Collections.unmodifiableList(new ArrayList<>(unique));
        }

        private static String safeLower(String value) {
            return value == null ? "" : value.toLowerCase(Locale.ROOT);
        }
    }
}

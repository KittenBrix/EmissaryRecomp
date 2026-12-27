package net.brawlonline.emissary;

/** What app/build.gradle generates, for the tests: a debug build (any feed allowed), its feeds the real ones (FakeWeb answers them). */
public final class BuildConfig {
    private BuildConfig() {}

    public static final boolean DEBUG = true;
    public static final boolean PERF_LOG = false;
    public static final boolean EMISSARY_PACK_PRERELEASES = false;
    public static final boolean UPDATE_FEED_OVERRIDDEN = true;
    public static final String UPDATE_TEST_RELEASE = "";
    public static final String UPDATE_FEED = "https://api.github.com/repos/KittenBrix/brawlonline.net/releases?per_page=20";
    public static final String EMISSARY_PACK_FEED = "https://api.github.com/repos/KittenBrix/EmissaryRecomp/releases?per_page=20";
}

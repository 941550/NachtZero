package com.nacht.zero;

import android.app.Activity;
import android.content.Context;
import android.content.res.Configuration;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.RenderEffect;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.os.CountDownTimer;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.OvershootInterpolator;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * Pure-Native Hardware-Accelerated Apple iOS 26 "Monochrome Obsidian Clear Water-Droplet"
 * Control Panel for Nacht·零 (v1.4.4 - High-Contrast Crystal Typography Edition).
 */
public final class MainActivity extends Activity implements ModuleStatus.StatusListener {

    private static final int[] CLAUSE_DURATIONS_SEC = {10, 4, 4};

    private static final String[] CLAUSE_SHORT_TAGS = {
            "① 封号高危",
            "② 离线非防封",
            "③ 风险自担"
    };

    private static final String[] CLAUSE_TITLES = {
            "Hook 注入 QQ 极易触发风控与封号",
            "零权限纯离线与「绝非防封」声明",
            "自愿承担封号后果与彻底免责条款"
    };

    private static final String[] CLAUSE_AGREE_LABELS = {
            "已知晓封号风险 · 下一项 (2/3)",
            "已知晓非防封声明 · 下一项 (3/3)",
            "自愿承担封号后果 · 同意进入"
    };

    private static final String[] CLAUSE_BODIES = {
            "【核心高危警告】本模块必须通过 LSPosed 框架注入（Hook）QQ / TIM 客户端进程，拦截通知管道并直接调用客户端内部非公开接口完成后台静默发包与消未读。\n\n"
                    + "• 封号与冻结后果：腾讯安全风控体系（QSec 等）对任何非官方 Hook 注入、内存挂载及内部接口调用均有严格检测。使用本模块随时可能触发风控，导致您的账号被强制下线、限制发言、短期或长期冻结（7～30 天以上），甚至直接【永久封号（永封且无法申诉解封）】！\n"
                    + "• 账号隔离铁律：严禁在主力大号、工作业务号、高价值等级号、绑定重要游戏/财产/实名信息的账号（包括系统应用分身内的账号）上启用本模块！若执意体验，仅限使用完全可承受永久封号损失的空白测试小号。",
            "【非官方与隐私边界】本模块仅供 Android 系统通知交互与个人技术研究学习交流，与腾讯公司（QQ / TIM）及星流（AstraFlow）/ 星河岛官方均无任何隶属、授权、认证或合作关系，严禁用于任何商业、群发或违规用途。\n\n"
                    + "• 纯离线 ≠ 防封号：本软件全包申请 0 项系统权限、不含任何联网代码，绝不收集、存储或上传任何聊天记录与账号隐私，亦绝不篡改客户端安全组件；但「零权限纯离线」绝不代表任何防封能力——只要在 LSPosed 中对 QQ 勾选启用本模块，就客观存在被客户端自身检测并处罚封号的风险！",
            "【责任归属与止损说明】下载、安装、在 LSPosed 中勾选激活作用域或使用本模块的任一功能，均代表您已充分知晓「Hook QQ 会导致封号」的客观风险，并属您本人完全自愿的自主行为。\n\n"
                    + "• 后果完全自担：因使用本模块引发的一切直接或间接后果（包括但不限于 QQ / TIM 账号被冻结或永久封号、社交关系与虚拟财产损失、消息延迟或漏发、客户端闪退及系统异常）均由您本人独自承担，模块开发者与插件分发平台不提供任何防封承诺，亦不承担任何赔偿、解封或连带责任。\n"
                    + "• 立即退出指引：若您无法接受哪怕 1% 的封号风险，请立即点击下方「不同意并退出」，前往 LSPosed 取消勾选本模块、强行停止 QQ 并彻底卸载本软件。"
    };

    private LiquidGlassUi.SceneController mScene;
    private LocalUiPrefs mUiPrefs;
    private FrameLayout mBlurTargetStage;
    private FrameLayout mDisclaimerOverlay;
    private LinearLayout mDisclaimerModalCard;
    private TextView[] mStepIndicatorPills;
    private LiquidGlassUi.SpecularGlassDrawable[] mStepIndicatorGlass;
    private TextView mModalHeaderTitle;
    private TextView mModalHeaderSub;
    private TextView mModalClauseHeading;
    private TextView mModalClauseBody;
    private ScrollView mClauseScroll;
    private ScrollView mMainScroll;
    private TextView mModalExitOrCancelBtn;
    private int mActiveClauseIndex = 0;
    private boolean mSequentialFlow = true;

    private FrameLayout mQuickRebootOverlay;
    private TextView mFullRebootTitleTv;
    private boolean mFullRebootConfirmArmed = false;
    private TextView mTimerBadge;
    private LiquidGlassUi.SpecularGlassDrawable mTimerBadgeGlass;
    private TextView mAgreeBtn;
    private LiquidGlassUi.SpecularGlassDrawable mAgreeBtnGlass;
    private CountDownTimer mCountdownTimer;
    private volatile boolean mModalLocked = false;
    private Object mApi33BackCookie;

    // Live reactive status widgets
    private LinearLayout mHeroStatusBox;
    private LiquidGlassUi.SpecularGlassDrawable mHeroStatusGlass;
    private TextView mHeroStatusHead;
    private TextView mHeroStatusDesc;
    private TextView mHeroScopeActionBtn;

    // Collapsible「本机环境」widgets
    private boolean mEnvExpanded = true;
    private TextView mEnvHeaderSummary;
    private LiquidGlassUi.ChevronIconView mEnvChevron;
    private LinearLayout mEnvBodyContainer;
    private TextView mEnvFrameworkPill;
    private TextView mEnvLspCheckBanner;
    private LiquidGlassUi.SpecularGlassDrawable mEnvCheckGlass;

    // Morphing Clear Water-Droplet Segmented Tab Bar
    private FrameLayout mSegTrackFrame;
    private View mSegDropletView;
    private TextView[] mSegButtons;
    private static final String STATE_SELECTED_TAB = "state_selected_tab";
    private static final String STATE_ENV_EXPANDED = "state_env_expanded";

    private int mSelectedTabIndex = 0;
    private boolean mSegDropletAnimating = false;
    private int mSegAnimToken = 0;
    private View mPaneGuide;
    private View mPaneDisclaimer;

    private void applyCrispShadow(TextView tv, boolean heading) {
        if (tv == null) return;
        float rad = LiquidGlassUi.dpF(this, heading ? 3.0f : 2.4f);
        float dy = LiquidGlassUi.dpF(this, 0.95f);
        tv.setShadowLayer(rad, 0f, dy, heading ? 0xCC000000 : 0xB8000000);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setupEdgeToEdgeBars();
        ModuleStatus.ensureInitialized();

        final LocalUiPrefs prefs = new LocalUiPrefs(this);
        mUiPrefs = prefs;

        FrameLayout rootFrame = new FrameLayout(this);
        rootFrame.setBackgroundColor(0xFF0B0D10);
        mScene = new LiquidGlassUi.SceneController(rootFrame);

        mBlurTargetStage = new FrameLayout(this);
        mBlurTargetStage.addView(new LiquidGlassUi.AuroraBackdropView(this, mScene), new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
        ));

        ScrollView scroll = new ScrollView(this);
        mMainScroll = scroll;
        scroll.setFillViewport(false);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setOnScrollChangeListener(new View.OnScrollChangeListener() {
            @Override
            public void onScrollChange(View v, int scrollX, int scrollY, int oldScrollX, int oldScrollY) {
                if (mScene != null) {
                    mScene.setScrollY(scrollY);
                }
            }
        });

        LinearLayout contentCol = new LinearLayout(this);
        contentCol.setOrientation(LinearLayout.VERTICAL);
        contentCol.setClipChildren(false);
        contentCol.setClipToPadding(false);
        final int baseHorizPad = dp(16);
        int topInset = Math.max(dp(44), getSystemDimenPx("status_bar_height") + dp(14));
        int botInset = Math.max(dp(24), getSystemDimenPx("navigation_bar_height") + dp(16));
        contentCol.setPadding(baseHorizPad, topInset, baseHorizPad, botInset);
        if (Build.VERSION.SDK_INT >= 30) {
            final LinearLayout insetTarget = contentCol;
            insetTarget.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
                @Override
                public WindowInsets onApplyWindowInsets(View v, WindowInsets insets) {
                    if (insets != null) {
                        Insets sys = insets.getInsets(
                                WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout()
                        );
                        int padLeft = baseHorizPad + Math.max(0, sys.left);
                        int padRight = baseHorizPad + Math.max(0, sys.right);
                        int padTop = Math.max(dp(22), sys.top + dp(14));
                        int padBot = Math.max(dp(20), sys.bottom + dp(16));
                        v.setPadding(padLeft, padTop, padRight, padBot);
                    }
                    return insets;
                }
            });
        }

        contentCol.addView(buildHeroCard(), cardLayoutParams(dp(13)));
        contentCol.addView(buildPermanentBanRiskBanner(), cardLayoutParams(dp(13)));
        contentCol.addView(buildDeviceEnvironmentCard(), cardLayoutParams(dp(13)));
        contentCol.addView(buildQuickRebootEntryCard(), cardLayoutParams(dp(13)));
        contentCol.addView(buildSegmentedBar(), cardLayoutParams(dp(13)));

        mPaneGuide = buildGuidePane();
        mPaneDisclaimer = buildDisclaimerPane();

        contentCol.addView(mPaneGuide);
        contentCol.addView(mPaneDisclaimer);

        int initialTab = 0;
        if (savedInstanceState != null) {
            initialTab = savedInstanceState.getInt(STATE_SELECTED_TAB, 0) == 1 ? 1 : 0;
            mEnvExpanded = savedInstanceState.getBoolean(STATE_ENV_EXPANDED, true);
            if (!mEnvExpanded) {
                if (mEnvBodyContainer != null) {
                    mEnvBodyContainer.setVisibility(View.GONE);
                }
                if (mEnvChevron != null) {
                    mEnvChevron.setRotation(180f);
                }
            }
        }
        selectTab(initialTab, false);

        scroll.addView(contentCol, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        ));
        mBlurTargetStage.addView(scroll, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
        ));
        rootFrame.addView(mBlurTargetStage, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
        ));

        mQuickRebootOverlay = buildQuickRebootOverlay();
        rootFrame.addView(mQuickRebootOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
        ));

        mDisclaimerOverlay = buildDisclaimerOverlay(prefs);
        rootFrame.addView(mDisclaimerOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
        ));

        setContentView(rootFrame);

        applySnapshotToUi(ModuleStatus.getLatestSnapshot());

        if (!prefs.isDisclaimerAccepted()) {
            openSequentialDisclaimerFlow();
        }
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        if (mScene != null) {
            mScene.onTouchEvent(ev);
        }
        return super.dispatchTouchEvent(ev);
    }

    @Override
    protected void onStart() {
        super.onStart();
        ModuleStatus.addListener(this);
    }

    @Override
    protected void onResume() {
        super.onResume();
        enforceDarkBarAppearance();
        if (mScene != null) {
            mScene.start();
        }
        ModuleStatus.refreshSnapshot();
    }

    @Override
    protected void onPause() {
        if (mScene != null) {
            mScene.stop();
        }
        super.onPause();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        enforceDarkBarAppearance();
        if (mScene != null) {
            mScene.notifyInteraction(800L);
        }
        Window w = getWindow();
        if (w != null && w.getDecorView() != null) {
            w.getDecorView().post(new Runnable() {
                @Override
                public void run() {
                    enforceDarkBarAppearance();
                    if (mScene != null) {
                        mScene.notifyInteraction(600L);
                    }
                }
            });
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            enforceDarkBarAppearance();
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        if (outState != null) {
            outState.putInt(STATE_SELECTED_TAB, mSelectedTabIndex);
            outState.putBoolean(STATE_ENV_EXPANDED, mEnvExpanded);
        }
    }

    @Override
    protected void onStop() {
        ModuleStatus.removeListener(this);
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        cancelTimer();
        if (mScene != null) {
            mScene.stop();
        }
        if (Build.VERSION.SDK_INT >= 33 && mApi33BackCookie != null) {
            Api33BackHelper.unregister(this, mApi33BackCookie);
            mApi33BackCookie = null;
        }
        super.onDestroy();
    }

    private void syncPredictiveBackCallback() {
        if (Build.VERSION.SDK_INT < 33) {
            return;
        }
        boolean interceptBack = mModalLocked
                || (mQuickRebootOverlay != null && mQuickRebootOverlay.getVisibility() == View.VISIBLE);
        if (interceptBack && mApi33BackCookie == null) {
            mApi33BackCookie = Api33BackHelper.register(this, new Runnable() {
                @Override
                public void run() {
                    if (mModalLocked) {
                        return;
                    }
                    if (mQuickRebootOverlay != null && mQuickRebootOverlay.getVisibility() == View.VISIBLE) {
                        closeQuickRebootModal();
                    }
                }
            });
        } else if (!interceptBack && mApi33BackCookie != null) {
            Api33BackHelper.unregister(this, mApi33BackCookie);
            mApi33BackCookie = null;
        }
    }

    private static final class Api33BackHelper {
        static Object register(Activity activity, final Runnable action) {
            try {
                android.window.OnBackInvokedCallback cb = new android.window.OnBackInvokedCallback() {
                    @Override
                    public void onBackInvoked() {
                        action.run();
                    }
                };
                activity.getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                        android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, cb
                );
                return cb;
            } catch (Throwable ignored) {
                return null;
            }
        }

        static void unregister(Activity activity, Object cookie) {
            try {
                if (cookie instanceof android.window.OnBackInvokedCallback) {
                    activity.getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(
                            (android.window.OnBackInvokedCallback) cookie
                    );
                }
            } catch (Throwable ignored) {
            }
        }
    }

    @Override
    public void onStatusUpdated(ModuleStatus.Snapshot snapshot) {
        applySnapshotToUi(snapshot);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event != null && event.getKeyCode() == KeyEvent.KEYCODE_BACK && mModalLocked) {
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    @Override
    public void onBackPressed() {
        if (mModalLocked) {
            return;
        }
        if (mQuickRebootOverlay != null && mQuickRebootOverlay.getVisibility() == View.VISIBLE) {
            closeQuickRebootModal();
            return;
        }
        super.onBackPressed();
    }

    private View buildHeroCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setClipChildren(false);
        card.setPadding(dp(18), dp(18), dp(18), dp(18));
        LiquidGlassUi.bindGlass(card, mScene, LiquidGlassUi.SpecularGlassDrawable.standardCard(this, 28f), 10f);

        LinearLayout topRow = new LinearLayout(this);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setGravity(Gravity.CENTER_VERTICAL);

        Bitmap avatarBmp = null;
        try {
            avatarBmp = BitmapFactory.decodeResource(getResources(), R.drawable.app_avatar);
        } catch (Throwable ignored) {
        }
        LiquidGlassUi.RoundedAvatarView avatarView = new LiquidGlassUi.RoundedAvatarView(this, avatarBmp, 15f);
        LinearLayout.LayoutParams avLp = new LinearLayout.LayoutParams(dp(50), dp(50));
        avLp.setMarginEnd(dp(13));
        topRow.addView(avatarView, avLp);

        LinearLayout titleCol = new LinearLayout(this);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams titleColLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);

        TextView titleTv = new TextView(this);
        titleTv.setText("Nacht·零");
        titleTv.setTextColor(Color.WHITE);
        titleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 21);
        titleTv.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        applyCrispShadow(titleTv, true);
        titleCol.addView(titleTv);

        TextView subTv = new TextView(this);
        subTv.setText("原生通知上岛");
        subTv.setTextColor(0xF0F1F5F9);
        subTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.6f);
        subTv.setPadding(0, dp(2), 0, 0);
        applyCrispShadow(subTv, false);
        titleCol.addView(subTv);
        topRow.addView(titleCol, titleColLp);

        TextView verPill = new TextView(this);
        verPill.setText("v1.4.4");
        verPill.setTextColor(Color.WHITE);
        verPill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.8f);
        verPill.setTypeface(Typeface.DEFAULT_BOLD);
        verPill.setPadding(dp(12), dp(5), dp(12), dp(5));
        applyCrispShadow(verPill, true);
        LiquidGlassUi.bindGlass(verPill, mScene, LiquidGlassUi.SpecularGlassDrawable.clearDroplet(this, 999f), 3f);
        topRow.addView(verPill);
        card.addView(topRow);

        mHeroStatusBox = new LinearLayout(this);
        mHeroStatusBox.setOrientation(LinearLayout.VERTICAL);
        mHeroStatusBox.setPadding(dp(14), dp(12), dp(14), dp(12));
        mHeroStatusGlass = LiquidGlassUi.SpecularGlassDrawable.innerCapsule(this, 19f, 0.08f, 0.76f, 0.50f, 0.10f);
        LiquidGlassUi.bindGlass(mHeroStatusBox, mScene, mHeroStatusGlass, 3f);
        LinearLayout.LayoutParams sbLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        sbLp.topMargin = dp(14);

        mHeroStatusHead = new TextView(this);
        mHeroStatusHead.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.8f);
        mHeroStatusHead.setTypeface(Typeface.DEFAULT_BOLD);
        applyCrispShadow(mHeroStatusHead, true);
        mHeroStatusBox.addView(mHeroStatusHead);

        mHeroStatusDesc = new TextView(this);
        mHeroStatusDesc.setTextColor(0xFAF8FAFC);
        mHeroStatusDesc.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.4f);
        mHeroStatusDesc.setLineSpacing(dp(3.2f), 1f);
        mHeroStatusDesc.setPadding(0, dp(5), 0, 0);
        applyCrispShadow(mHeroStatusDesc, false);
        mHeroStatusBox.addView(mHeroStatusDesc);

        mHeroScopeActionBtn = new TextView(this);
        mHeroScopeActionBtn.setText("一键授权 QQ 与系统框架作用域");
        mHeroScopeActionBtn.setGravity(Gravity.CENTER);
        mHeroScopeActionBtn.setTextColor(Color.WHITE);
        mHeroScopeActionBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.4f);
        mHeroScopeActionBtn.setTypeface(Typeface.DEFAULT_BOLD);
        mHeroScopeActionBtn.setPadding(dp(12), dp(8.5f), dp(12), dp(8.5f));
        applyCrispShadow(mHeroScopeActionBtn, true);
        LiquidGlassUi.bindGlass(
                mHeroScopeActionBtn, mScene,
                LiquidGlassUi.SpecularGlassDrawable.clearDroplet(this, 13f, 1f, 1f, 1f, 0.14f), 3f
        );
        mHeroScopeActionBtn.setVisibility(View.GONE);
        mHeroScopeActionBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                ModuleStatus.requestRecommendedScope(MainActivity.this);
            }
        });
        LinearLayout.LayoutParams actLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        actLp.topMargin = dp(9);
        mHeroStatusBox.addView(mHeroScopeActionBtn, actLp);

        card.addView(mHeroStatusBox, sbLp);
        return card;
    }

    private View buildPermanentBanRiskBanner() {
        LinearLayout banner = new LinearLayout(this);
        banner.setOrientation(LinearLayout.VERTICAL);
        banner.setPadding(dp(16), dp(13), dp(16), dp(13));
        LiquidGlassUi.bindGlass(
                banner, mScene,
                LiquidGlassUi.SpecularGlassDrawable.tintedCard(this, 24f, 0.92f, 0.15f, 0.32f, 0.12f), 8f
        );

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);

        TextView head = new TextView(this);
        head.setText("⛔ 封号高危提示 · 严禁用于主力大号");
        head.setTextColor(0xFFFFE4E6);
        head.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        head.setTypeface(Typeface.DEFAULT_BOLD);
        applyCrispShadow(head, true);
        top.addView(head, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView action = new TextView(this);
        action.setText("必读免责声明 ›");
        action.setTextColor(0xFFFFCCD5);
        action.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.8f);
        action.setTypeface(Typeface.DEFAULT_BOLD);
        applyCrispShadow(action, true);
        top.addView(action);
        banner.addView(top);

        TextView desc = new TextView(this);
        desc.setText("本模块需通过 LSPosed 注入（Hook）QQ / TIM 进程实现后台发包，随时可能触发腾讯风控导致账号冻结甚至永久封号，请仅在可承受封禁损失的测试小号上启用，风险完全自担。");
        desc.setTextColor(0xFAFFF1F2);
        desc.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.1f);
        desc.setLineSpacing(dp(2.8f), 1f);
        desc.setPadding(0, dp(5), 0, 0);
        applyCrispShadow(desc, false);
        banner.addView(desc);

        attachPressFeedback(banner);
        banner.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                selectTab(1, true);
                if (mMainScroll != null) {
                    mMainScroll.post(new Runnable() {
                        @Override
                        public void run() {
                            View anchor = mSegTrackFrame != null ? mSegTrackFrame : mPaneDisclaimer;
                            if (anchor != null) {
                                int topClearance = Math.max(dp(52), getSystemDimenPx("status_bar_height") + dp(14));
                                mMainScroll.smoothScrollTo(0, Math.max(0, anchor.getTop() - topClearance));
                            }
                        }
                    });
                }
            }
        });
        return banner;
    }

    private View buildDeviceEnvironmentCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setClipChildren(false);
        card.setPadding(dp(16), dp(15), dp(16), dp(15));
        LiquidGlassUi.bindGlass(card, mScene, LiquidGlassUi.SpecularGlassDrawable.standardCard(this, 26f), 9f);

        String rawModel = safeStr(Build.MODEL, "Android");
        String rawBrand = formatBrand(safeStr(Build.BRAND, safeStr(Build.MANUFACTURER, "")));
        String fullModel = (!TextUtils.isEmpty(rawBrand) && !rawModel.toLowerCase().startsWith(rawBrand.toLowerCase()))
                ? (rawBrand + " " + rawModel)
                : rawModel;
        String release = safeStr(Build.VERSION.RELEASE, "15");
        int sdkInt = Build.VERSION.SDK_INT;
        String firmware = safeStr(Build.DISPLAY, safeStr(Build.ID, "Unknown"));

        LinearLayout headerRow = new LinearLayout(this);
        headerRow.setOrientation(LinearLayout.HORIZONTAL);
        headerRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView titleTv = new TextView(this);
        titleTv.setText("本机环境");
        titleTv.setTextColor(Color.WHITE);
        titleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f);
        titleTv.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        applyCrispShadow(titleTv, true);
        headerRow.addView(titleTv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        mEnvHeaderSummary = new TextView(this);
        mEnvHeaderSummary.setText(rawModel + " · Android " + release);
        mEnvHeaderSummary.setTextColor(0xF0F1F5F9);
        mEnvHeaderSummary.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        applyCrispShadow(mEnvHeaderSummary, false);
        headerRow.addView(mEnvHeaderSummary);

        mEnvChevron = new LiquidGlassUi.ChevronIconView(this);
        LinearLayout.LayoutParams chevLp = new LinearLayout.LayoutParams(dp(18), dp(18));
        chevLp.setMarginStart(dp(5));
        headerRow.addView(mEnvChevron, chevLp);

        headerRow.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                mEnvExpanded = !mEnvExpanded;
                if (mEnvBodyContainer != null) {
                    mEnvBodyContainer.setVisibility(mEnvExpanded ? View.VISIBLE : View.GONE);
                }
                syncClampedScrollToScene(650L);
                if (mEnvChevron != null) {
                    mEnvChevron.animate()
                            .rotation(mEnvExpanded ? 0f : 180f)
                            .setDuration(220L)
                            .setInterpolator(new DecelerateInterpolator())
                            .start();
                }
            }
        });
        card.addView(headerRow);

        mEnvBodyContainer = new LinearLayout(this);
        mEnvBodyContainer.setOrientation(LinearLayout.VERTICAL);
        mEnvBodyContainer.setClipChildren(false);
        LinearLayout.LayoutParams bodyLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        bodyLp.topMargin = dp(12);

        LinearLayout row1 = new LinearLayout(this);
        row1.setOrientation(LinearLayout.HORIZONTAL);
        TextView pillModel = createEnvCapsulePill("机型：" + fullModel);
        TextView pillSys = createEnvCapsulePill("系统：Android " + release + " (API " + sdkInt + ")");
        LinearLayout.LayoutParams leftColLp1 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        leftColLp1.setMarginEnd(dp(8));
        row1.addView(pillModel, leftColLp1);
        row1.addView(pillSys, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        mEnvBodyContainer.addView(row1);

        LinearLayout row2 = new LinearLayout(this);
        row2.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams row2Lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        row2Lp.topMargin = dp(8);

        TextView pillFw = createEnvCapsulePill("固件：" + firmware);
        mEnvFrameworkPill = createEnvCapsulePill("框架：检测中...");
        LinearLayout.LayoutParams leftColLp2 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        leftColLp2.setMarginEnd(dp(8));
        row2.addView(pillFw, leftColLp2);
        row2.addView(mEnvFrameworkPill, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        mEnvBodyContainer.addView(row2, row2Lp);

        mEnvLspCheckBanner = new TextView(this);
        mEnvLspCheckBanner.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.9f);
        mEnvLspCheckBanner.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        mEnvLspCheckBanner.setLineSpacing(dp(2.2f), 1f);
        mEnvLspCheckBanner.setPadding(dp(12), dp(9), dp(12), dp(9));
        applyCrispShadow(mEnvLspCheckBanner, false);
        mEnvCheckGlass = LiquidGlassUi.SpecularGlassDrawable.innerCapsule(this, 14f, 0.08f, 0.76f, 0.50f, 0.09f);
        LiquidGlassUi.bindGlass(mEnvLspCheckBanner, mScene, mEnvCheckGlass, 2f);
        LinearLayout.LayoutParams chkLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        chkLp.topMargin = dp(9);
        mEnvBodyContainer.addView(mEnvLspCheckBanner, chkLp);

        card.addView(mEnvBodyContainer, bodyLp);
        return card;
    }

    private TextView createEnvCapsulePill(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(Color.WHITE);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.7f);
        tv.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        tv.setSingleLine(true);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        tv.setPadding(dp(11), dp(9.5f), dp(11), dp(9.5f));
        applyCrispShadow(tv, false);
        LiquidGlassUi.bindGlass(
                tv, mScene,
                LiquidGlassUi.SpecularGlassDrawable.innerCapsule(this, 15f, 0f, 0f, 0f, 0f), 2f
        );
        return tv;
    }

    private void applySnapshotToUi(ModuleStatus.Snapshot snap) {
        if (snap == null) {
            snap = ModuleStatus.Snapshot.disconnected();
        }
        String fwName = TextUtils.isEmpty(snap.frameworkName) ? "LSPosed" : snap.frameworkName;
        String fwVerSuffix = TextUtils.isEmpty(snap.frameworkVersion) ? "" : (" " + snap.frameworkVersion);

        if (!snap.serviceConnected) {
            if (mHeroStatusGlass != null) {
                mHeroStatusGlass.setTint(0.92f, 0.16f, 0.32f, 0.14f);
            }
            mHeroStatusHead.setText("○ 模块未激活或 LSPosed 版本不支持");
            mHeroStatusHead.setTextColor(0xFFFFCCD5);
            mHeroStatusDesc.setText("未检测到 libxposed API 102 服务连接。请确认已安装支持 API 102 的新版 LSPosed，并在管理器中启用本模块。");
            mHeroScopeActionBtn.setVisibility(View.GONE);

            mEnvFrameworkPill.setText("框架：未激活 (需 API 102)");
            mEnvFrameworkPill.setTextColor(0xFFFFCCD5);
            mEnvLspCheckBanner.setText("✕ LSPosed 版本检查：未连接框架服务（本模块与星流均要求 LSPosed API ≥ 102）");
            mEnvLspCheckBanner.setTextColor(0xFFFFE4E6);
            if (mEnvCheckGlass != null) {
                mEnvCheckGlass.setTint(0.92f, 0.16f, 0.32f, 0.12f);
            }
            return;
        }

        if (!snap.isApiVersionSupported()) {
            if (mHeroStatusGlass != null) {
                mHeroStatusGlass.setTint(0.95f, 0.62f, 0.10f, 0.14f);
            }
            mHeroStatusHead.setText("⚠️ LSPosed API 版本过低 (API " + snap.apiVersion + " < 102)");
            mHeroStatusHead.setTextColor(0xFFFDE68A);
            mHeroStatusDesc.setText("检测到 " + fwName + fwVerSuffix + " (API " + snap.apiVersion
                    + ")，低于所需的 API 102，请升级至新版 LSPosed 框架。");
            mHeroScopeActionBtn.setVisibility(View.GONE);

            mEnvFrameworkPill.setText("框架：" + fwName + " API " + snap.apiVersion);
            mEnvFrameworkPill.setTextColor(0xFFFDE68A);
            mEnvLspCheckBanner.setText("⚠ LSPosed 版本检查未通过：当前 API " + snap.apiVersion + " 低于最低要求 API 102");
            mEnvLspCheckBanner.setTextColor(0xFFFEF3C7);
            if (mEnvCheckGlass != null) {
                mEnvCheckGlass.setTint(0.95f, 0.62f, 0.10f, 0.12f);
            }
            return;
        }

        mEnvFrameworkPill.setText("框架：" + fwName + " API " + snap.apiVersion);
        mEnvFrameworkPill.setTextColor(Color.WHITE);

        boolean hasQq = snap.hasQqOrTimScope();
        boolean hasSys = snap.hasSystemFrameworkScope();

        if (!hasQq) {
            if (mHeroStatusGlass != null) {
                mHeroStatusGlass.setTint(0.95f, 0.62f, 0.10f, 0.13f);
            }
            mHeroStatusHead.setText("● " + fwName + " API " + snap.apiVersion + " 校验通过 · 待勾选 QQ");
            mHeroStatusHead.setTextColor(0xFFFDE68A);
            mHeroStatusDesc.setText("LSPosed" + fwVerSuffix + " 版本检查已通过，但作用域尚未包含 QQ / TIM，点击下方按钮或前往管理器勾选即可生效。");
            mHeroScopeActionBtn.setVisibility(View.VISIBLE);

            mEnvLspCheckBanner.setText("✓ LSPosed 版本检查通过：" + fwName + fwVerSuffix
                    + " (API " + snap.apiVersion + " ≥ 102) · 待授权 QQ 作用域");
            mEnvLspCheckBanner.setTextColor(0xFFFEF3C7);
            if (mEnvCheckGlass != null) {
                mEnvCheckGlass.setTint(0.95f, 0.62f, 0.10f, 0.12f);
            }
        } else {
            if (mHeroStatusGlass != null) {
                mHeroStatusGlass.setTint(0.08f, 0.78f, 0.52f, 0.10f);
            }
            mHeroStatusHead.setText("● " + fwName + " API " + snap.apiVersion + " 已就绪 · 全功能默认开启");
            mHeroStatusHead.setTextColor(0xFF86EFAC);
            mHeroStatusDesc.setText(hasSys
                    ? "QQ 与系统框架双作用域已挂载，私聊、群聊直回及自动收岛均已就绪。"
                    : "QQ 作用域已挂载；建议补勾「系统框架」以支持强杀后台离线推送唤醒。");
            mHeroScopeActionBtn.setVisibility(hasSys ? View.GONE : View.VISIBLE);
            if (!hasSys) {
                mHeroScopeActionBtn.setText("一键补勾「系统框架」作用域");
            }

            String scopeTag = hasSys ? "QQ + 系统框架已挂载" : "QQ 已挂载 (系统框架未勾)";
            mEnvLspCheckBanner.setText("✓ LSPosed 版本检查通过：" + fwName + fwVerSuffix
                    + " (API " + snap.apiVersion + " ≥ 102) · " + scopeTag);
            mEnvLspCheckBanner.setTextColor(0xFFBBF7D0);
            if (mEnvCheckGlass != null) {
                mEnvCheckGlass.setTint(0.08f, 0.78f, 0.52f, 0.09f);
            }
        }
    }

    private static String safeStr(String val, String fallback) {
        return TextUtils.isEmpty(val) ? fallback : val.trim();
    }

    private static String formatBrand(String raw) {
        if (TextUtils.isEmpty(raw)) return "";
        String t = raw.trim();
        if ("oneplus".equalsIgnoreCase(t)) return "OnePlus";
        if ("oppo".equalsIgnoreCase(t)) return "OPPO";
        if ("realme".equalsIgnoreCase(t)) return "realme";
        if ("vivo".equalsIgnoreCase(t)) return "vivo";
        if ("iqoo".equalsIgnoreCase(t)) return "iQOO";
        if ("xiaomi".equalsIgnoreCase(t)) return "Xiaomi";
        if ("redmi".equalsIgnoreCase(t)) return "Redmi";
        if (t.length() > 1) {
            return Character.toUpperCase(t.charAt(0)) + t.substring(1);
        }
        return t.toUpperCase();
    }

    private View buildQuickRebootEntryCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setClipChildren(false);
        card.setPadding(dp(16), dp(14), dp(16), dp(14));
        LiquidGlassUi.bindGlass(card, mScene, LiquidGlassUi.SpecularGlassDrawable.standardCard(this, 25f), 9f);

        LiquidGlassUi.RefreshIconView iconView = new LiquidGlassUi.RefreshIconView(this, mScene);
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(dp(42), dp(42));
        ilp.setMarginEnd(dp(13));
        card.addView(iconView, ilp);

        LinearLayout textCol = new LinearLayout(this);
        textCol.setOrientation(LinearLayout.VERTICAL);

        TextView titleTv = new TextView(this);
        titleTv.setText("快捷重启");
        titleTv.setTextColor(Color.WHITE);
        titleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f);
        titleTv.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        applyCrispShadow(titleTv, true);
        textCol.addView(titleTv);

        TextView subTv = new TextView(this);
        subTv.setText("一键重载系统界面与 QQ 双进程作用域");
        subTv.setTextColor(0xF0F1F5F9);
        subTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.3f);
        subTv.setPadding(0, dp(3), 0, 0);
        applyCrispShadow(subTv, false);
        textCol.addView(subTv);

        card.addView(textCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView arrowTv = new TextView(this);
        arrowTv.setText("›");
        arrowTv.setTextColor(Color.WHITE);
        arrowTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 21f);
        arrowTv.setPadding(dp(8), 0, dp(2), 0);
        applyCrispShadow(arrowTv, true);
        card.addView(arrowTv);

        attachPressFeedback(card);
        card.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openQuickRebootModal();
            }
        });
        return card;
    }

    private FrameLayout buildQuickRebootOverlay() {
        FrameLayout overlay = new FrameLayout(this);
        overlay.setBackgroundColor(0xB8040507);
        overlay.setClickable(true);
        overlay.setFocusable(true);
        overlay.setVisibility(View.GONE);
        overlay.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                closeQuickRebootModal();
            }
        });

        LinearLayout sheet = new LinearLayout(this);
        sheet.setOrientation(LinearLayout.VERTICAL);
        sheet.setClickable(true);
        sheet.setClipChildren(false);
        sheet.setPadding(dp(20), dp(22), dp(20), dp(20));
        LiquidGlassUi.bindGlass(
                sheet, mScene,
                LiquidGlassUi.SpecularGlassDrawable.modalSheet(this, 30f, 0f, 0f, 0f, 0f), 18f
        );

        TextView titleTv = new TextView(this);
        titleTv.setText("快捷重启");
        titleTv.setGravity(Gravity.CENTER);
        titleTv.setTextColor(Color.WHITE);
        titleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f);
        titleTv.setTypeface(Typeface.DEFAULT_BOLD);
        applyCrispShadow(titleTv, true);
        sheet.addView(titleTv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ));

        TextView subTv = new TextView(this);
        subTv.setText("需要 Root 权限以重新加载模块作用域");
        subTv.setGravity(Gravity.CENTER);
        subTv.setTextColor(0xEBF1F5F9);
        subTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.3f);
        subTv.setPadding(0, dp(4), 0, dp(16));
        applyCrispShadow(subTv, false);
        sheet.addView(subTv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ));

        sheet.addView(createRebootOptionCard(
                "同时重启系统界面与 QQ",
                "更新模块或首次激活作用域后一键生效",
                "推荐",
                true,
                false,
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        closeQuickRebootModal();
                        RootRebootHelper.execute(MainActivity.this, RootRebootHelper.ACTION_BOTH_SYSUI_AND_QQ);
                    }
                }
        ), cardLayoutParams(dp(10)));

        sheet.addView(createRebootOptionCard(
                "仅重启系统界面",
                "重新加载 SystemUI 流体云与星河岛通知卡片渲染",
                null,
                false,
                false,
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        closeQuickRebootModal();
                        RootRebootHelper.execute(MainActivity.this, RootRebootHelper.ACTION_ONLY_SYSUI);
                    }
                }
        ), cardLayoutParams(dp(10)));

        sheet.addView(createRebootOptionCard(
                "仅重启 QQ / TIM",
                "强行停止宿主后台进程，下次打开即挂载最新直回钩子",
                null,
                false,
                false,
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        closeQuickRebootModal();
                        RootRebootHelper.execute(MainActivity.this, RootRebootHelper.ACTION_ONLY_QQ);
                    }
                }
        ), cardLayoutParams(dp(10)));

        sheet.addView(createRebootOptionCard(
                "重启手机（重载系统框架）",
                "首次勾选「系统框架」作用域后需整机重启生效",
                null,
                false,
                true,
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        if (!mFullRebootConfirmArmed) {
                            mFullRebootConfirmArmed = true;
                            if (mFullRebootTitleTv != null) {
                                mFullRebootTitleTv.setText("⚠️ 再次点击确认立即重启手机");
                                mFullRebootTitleTv.setTextColor(0xFFFFCCD5);
                            }
                            return;
                        }
                        closeQuickRebootModal();
                        RootRebootHelper.execute(MainActivity.this, RootRebootHelper.ACTION_FULL_REBOOT);
                    }
                }
        ), cardLayoutParams(dp(14)));

        TextView cancelBtn = new TextView(this);
        cancelBtn.setText("取消");
        cancelBtn.setGravity(Gravity.CENTER);
        cancelBtn.setTextColor(Color.WHITE);
        cancelBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        cancelBtn.setTypeface(Typeface.DEFAULT_BOLD);
        cancelBtn.setPadding(0, dp(11), 0, dp(11));
        applyCrispShadow(cancelBtn, true);
        LiquidGlassUi.bindGlass(
                cancelBtn, mScene,
                LiquidGlassUi.SpecularGlassDrawable.modalInner(this, 16f, 1f, 1f, 1f, 0.06f), 2f
        );
        attachPressFeedback(cancelBtn);
        cancelBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                closeQuickRebootModal();
            }
        });
        sheet.addView(cancelBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ));

        FrameLayout.LayoutParams slp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
        );
        slp.leftMargin = dp(20);
        slp.rightMargin = dp(20);
        overlay.addView(sheet, slp);
        return overlay;
    }

    private View createRebootOptionCard(String title,
                                        String sub,
                                        String badgeText,
                                        boolean highlighted,
                                        boolean isFullReboot,
                                        View.OnClickListener onClick) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(15), dp(13), dp(15), dp(13));
        if (highlighted) {
            LiquidGlassUi.bindGlass(
                    box, mScene,
                    LiquidGlassUi.SpecularGlassDrawable.modalInner(this, 18f, 1f, 1f, 1f, 0.10f), 3f
            );
        } else if (isFullReboot) {
            LiquidGlassUi.bindGlass(
                    box, mScene,
                    LiquidGlassUi.SpecularGlassDrawable.modalInner(this, 18f, 0.92f, 0.16f, 0.32f, 0.12f), 3f
            );
        } else {
            LiquidGlassUi.bindGlass(
                    box, mScene,
                    LiquidGlassUi.SpecularGlassDrawable.modalInner(this, 18f, 0f, 0f, 0f, 0f), 2f
            );
        }

        LinearLayout topRow = new LinearLayout(this);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView t = new TextView(this);
        t.setText(title);
        t.setTextColor(Color.WHITE);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.8f);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        applyCrispShadow(t, true);
        topRow.addView(t, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        if (isFullReboot) {
            mFullRebootTitleTv = t;
        }

        if (!TextUtils.isEmpty(badgeText)) {
            TextView badge = new TextView(this);
            badge.setText(badgeText);
            badge.setTextColor(Color.WHITE);
            badge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.8f);
            badge.setTypeface(Typeface.DEFAULT_BOLD);
            badge.setPadding(dp(10), dp(3), dp(10), dp(3));
            applyCrispShadow(badge, true);
            LiquidGlassUi.bindGlass(
                    badge, mScene,
                    LiquidGlassUi.SpecularGlassDrawable.clearDroplet(this, 999f, 1f, 1f, 1f, 0.14f), 2f
            );
            topRow.addView(badge);
        }
        box.addView(topRow);

        TextView s = new TextView(this);
        s.setText(sub);
        s.setTextColor(0xF0F1F5F9);
        s.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.1f);
        s.setPadding(0, dp(4), 0, 0);
        applyCrispShadow(s, false);
        box.addView(s);

        attachPressFeedback(box);
        box.setOnClickListener(onClick);
        return box;
    }

    private void openQuickRebootModal() {
        if (mQuickRebootOverlay == null || mModalLocked) return;
        mFullRebootConfirmArmed = false;
        if (mFullRebootTitleTv != null) {
            mFullRebootTitleTv.setText("重启手机（重载系统框架）");
            mFullRebootTitleTv.setTextColor(Color.WHITE);
        }
        if (mBlurTargetStage != null && Build.VERSION.SDK_INT >= 31) {
            try {
                mBlurTargetStage.setRenderEffect(RenderEffect.createBlurEffect(dp(16), dp(16), Shader.TileMode.CLAMP));
            } catch (Throwable ignored) {
            }
        }
        mQuickRebootOverlay.setVisibility(View.VISIBLE);
        if (mScene != null) mScene.setModalActive(true);
        syncPredictiveBackCallback();
    }

    private void closeQuickRebootModal() {
        mFullRebootConfirmArmed = false;
        if (mQuickRebootOverlay != null) {
            mQuickRebootOverlay.setVisibility(View.GONE);
        }
        if (mScene != null) {
            mScene.setModalActive(mModalLocked);
        }
        if (!mModalLocked && mBlurTargetStage != null && Build.VERSION.SDK_INT >= 31) {
            try {
                mBlurTargetStage.setRenderEffect(null);
            } catch (Throwable ignored) {
            }
        }
        syncPredictiveBackCallback();
    }

    private View buildSegmentedBar() {
        final int trackPad = dp(4);
        final LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        btnRow.setElevation(LiquidGlassUi.dpF(this, 2f));

        mSegDropletView = new View(this);
        LiquidGlassUi.bindGlass(
                mSegDropletView, mScene,
                LiquidGlassUi.SpecularGlassDrawable.clearDroplet(this, 999f, 1f, 1f, 1f, 0.14f), 0f
        );

        FrameLayout track = new FrameLayout(this) {
            @Override
            protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
                int totalW = MeasureSpec.getSize(widthMeasureSpec);
                int innerW = Math.max(0, totalW - trackPad * 2);
                btnRow.measure(
                        MeasureSpec.makeMeasureSpec(innerW, MeasureSpec.EXACTLY),
                        MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
                );
                int innerH = btnRow.getMeasuredHeight();
                int pillW = innerW / 2;
                mSegDropletView.measure(
                        MeasureSpec.makeMeasureSpec(pillW, MeasureSpec.EXACTLY),
                        MeasureSpec.makeMeasureSpec(innerH, MeasureSpec.EXACTLY)
                );
                setMeasuredDimension(totalW, innerH + trackPad * 2);
            }

            @Override
            protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
                int innerW = Math.max(0, (right - left) - trackPad * 2);
                int innerH = Math.max(0, (bottom - top) - trackPad * 2);
                int pillW = innerW / 2;
                mSegDropletView.layout(trackPad, trackPad, trackPad + pillW, trackPad + innerH);
                btnRow.layout(trackPad, trackPad, trackPad + innerW, trackPad + innerH);
                if (!mSegDropletAnimating) {
                    mSegDropletView.setTranslationX(mSelectedTabIndex == 1 ? pillW : 0f);
                }
            }
        };
        mSegTrackFrame = track;
        track.setClipChildren(false);
        LiquidGlassUi.bindGlass(track, mScene, LiquidGlassUi.SpecularGlassDrawable.standardCard(this, 999f), 8f);

        track.addView(mSegDropletView);

        String[] labels = {"配对指南", "免责声明"};
        mSegButtons = new TextView[labels.length];
        for (int i = 0; i < labels.length; i++) {
            final int idx = i;
            TextView btn = new TextView(this);
            btn.setText(labels[i]);
            btn.setGravity(Gravity.CENTER);
            btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.8f);
            btn.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
            btn.setPadding(0, dp(10), 0, dp(10));
            applyCrispShadow(btn, true);
            btn.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    selectTab(idx, true);
                }
            });
            mSegButtons[i] = btn;
            btnRow.addView(btn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        }
        track.addView(btnRow);
        return track;
    }

    private void syncClampedScrollToScene(final long wakeMs) {
        if (mScene != null) {
            mScene.notifyInteraction(wakeMs);
        }
        if (mMainScroll != null) {
            mMainScroll.post(new Runnable() {
                @Override
                public void run() {
                    if (mMainScroll != null && mScene != null) {
                        mScene.setScrollY(mMainScroll.getScrollY());
                        mScene.notifyInteraction(wakeMs);
                    }
                }
            });
        }
    }

    private void selectTab(int index, boolean animate) {
        boolean changed = (mSelectedTabIndex != index);
        mSelectedTabIndex = index;
        if (mSegButtons != null) {
            for (int i = 0; i < mSegButtons.length; i++) {
                boolean active = (i == index);
                mSegButtons[i].setTextColor(active ? Color.WHITE : 0xCCCBD5E1);
            }
        }
        if (mPaneGuide != null) mPaneGuide.setVisibility(index == 0 ? View.VISIBLE : View.GONE);
        if (mPaneDisclaimer != null) mPaneDisclaimer.setVisibility(index == 1 ? View.VISIBLE : View.GONE);
        if (changed) {
            syncClampedScrollToScene(700L);
        }

        if (mSegDropletView != null && mSegTrackFrame != null && mSegTrackFrame.getWidth() > dp(8)) {
            final int token = ++mSegAnimToken;
            final int pillW = (mSegTrackFrame.getWidth() - dp(8)) / 2;
            final float targetX = index == 1 ? pillW : 0f;
            mSegDropletView.animate().cancel();
            if (animate && changed) {
                mSegDropletAnimating = true;
                mSegDropletView.animate()
                        .translationX(targetX)
                        .scaleX(1.05f)
                        .scaleY(0.95f)
                        .setDuration(180L)
                        .setInterpolator(new DecelerateInterpolator())
                        .withEndAction(new Runnable() {
                            @Override
                            public void run() {
                                if (token != mSegAnimToken) {
                                    return;
                                }
                                mSegDropletView.animate()
                                        .scaleX(1f)
                                        .scaleY(1f)
                                        .setDuration(200L)
                                        .setInterpolator(new OvershootInterpolator(1.2f))
                                        .withEndAction(new Runnable() {
                                            @Override
                                            public void run() {
                                                if (token != mSegAnimToken) {
                                                    return;
                                                }
                                                mSegDropletAnimating = false;
                                                mSegDropletView.setTranslationX(targetX);
                                            }
                                        })
                                        .start();
                            }
                        })
                        .start();
            } else {
                mSegDropletAnimating = false;
                mSegDropletView.setScaleX(1f);
                mSegDropletView.setScaleY(1f);
                mSegDropletView.setTranslationX(targetX);
            }
        }
    }

    private View buildGuidePane() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setClipChildren(false);
        card.setPadding(dp(18), dp(16), dp(18), dp(16));
        LiquidGlassUi.bindGlass(card, mScene, LiquidGlassUi.SpecularGlassDrawable.standardCard(this, 28f), 9f);
        addGroupHeader(card, "星河岛无缝配对三步核对", 0xF2F1F5F9);

        addGuideStep(card, "1", "确认 LSPosed API 102 与作用域（注意封号风险）",
                "本模块采用现代 libxposed API 102 架构，需在 LSPosed 中勾选「QQ」（或 TIM）与「系统框架」并重启一次 QQ 生效。⚠️ 勾选 QQ 作用域即会注入客户端进程，存在触发风控导致冻结或永久封号风险，严禁在主力大号上启用！", true);
        addGuideStep(card, "2", "开启星流「通知上岛」",
                "打开星流 App →「星河岛」→「通知上岛」，勾选 QQ（建议同时开启「首条通知自动展开」与「屏蔽系统横幅」）。", true);
        addGuideStep(card, "3", "全自动直回与收岛",
                "收到好友私聊或群聊通知时，直接在星河岛卡片输入框发送即可静默回消息、自动消未读并收回胶囊，全程零切屏。", false);
        return card;
    }

    private View buildDisclaimerPane() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setClipChildren(false);
        card.setPadding(dp(18), dp(16), dp(18), dp(18));
        LiquidGlassUi.bindGlass(
                card, mScene,
                LiquidGlassUi.SpecularGlassDrawable.tintedCard(this, 28f, 0.92f, 0.16f, 0.32f, 0.08f), 9f
        );
        addGroupHeader(card, "⛔ Hook QQ 封号高危警示与分项免责声明（点击单块可独立重读）", 0xFFFFCCD5);

        for (int i = 0; i < CLAUSE_TITLES.length; i++) {
            final int idx = i;
            addInteractiveClauseCard(card, i, new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    openDisclaimerBlockPopup(idx, false);
                }
            });
        }

        TextView reopenAllBtn = new TextView(this);
        reopenAllBtn.setText("重新依次弹出全部 3 项免责声明 (10s / 4s / 4s)");
        reopenAllBtn.setGravity(Gravity.CENTER);
        reopenAllBtn.setTextColor(Color.WHITE);
        reopenAllBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.3f);
        reopenAllBtn.setTypeface(Typeface.DEFAULT_BOLD);
        reopenAllBtn.setPadding(dp(14), dp(11.5f), dp(14), dp(11.5f));
        applyCrispShadow(reopenAllBtn, true);
        LiquidGlassUi.bindGlass(
                reopenAllBtn, mScene,
                LiquidGlassUi.SpecularGlassDrawable.clearDroplet(this, 16f, 0.92f, 0.14f, 0.32f, 0.18f), 3f
        );
        attachPressFeedback(reopenAllBtn);
        reopenAllBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openSequentialDisclaimerFlow();
            }
        });
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        blp.topMargin = dp(4);
        card.addView(reopenAllBtn, blp);
        return card;
    }

    private FrameLayout buildDisclaimerOverlay(final LocalUiPrefs prefs) {
        FrameLayout overlay = new FrameLayout(this);
        overlay.setBackgroundColor(0xBD040507);
        overlay.setClickable(true);
        overlay.setFocusable(true);
        overlay.setVisibility(View.GONE);

        mDisclaimerModalCard = new LinearLayout(this);
        mDisclaimerModalCard.setOrientation(LinearLayout.VERTICAL);
        mDisclaimerModalCard.setClipChildren(false);
        mDisclaimerModalCard.setPadding(dp(20), dp(20), dp(20), dp(20));
        LiquidGlassUi.bindGlass(
                mDisclaimerModalCard, mScene,
                LiquidGlassUi.SpecularGlassDrawable.modalSheet(this, 30f, 0.92f, 0.15f, 0.32f, 0.06f), 18f
        );

        LinearLayout stepRow = new LinearLayout(this);
        stepRow.setOrientation(LinearLayout.HORIZONTAL);
        mStepIndicatorPills = new TextView[CLAUSE_TITLES.length];
        mStepIndicatorGlass = new LiquidGlassUi.SpecularGlassDrawable[CLAUSE_TITLES.length];
        for (int i = 0; i < CLAUSE_TITLES.length; i++) {
            TextView pill = new TextView(this);
            pill.setText(CLAUSE_SHORT_TAGS[i]);
            pill.setGravity(Gravity.CENTER);
            pill.setSingleLine(true);
            pill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
            pill.setTypeface(Typeface.DEFAULT_BOLD);
            pill.setPadding(dp(6), dp(5), dp(6), dp(5));
            applyCrispShadow(pill, true);
            LiquidGlassUi.SpecularGlassDrawable g = LiquidGlassUi.SpecularGlassDrawable.modalInner(
                    this, 999f, 0f, 0f, 0f, 0f
            );
            LiquidGlassUi.bindGlass(pill, mScene, g, 2f);
            LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (i < CLAUSE_TITLES.length - 1) {
                plp.setMarginEnd(dp(6));
            }
            mStepIndicatorPills[i] = pill;
            mStepIndicatorGlass[i] = g;
            stepRow.addView(pill, plp);
        }
        LinearLayout.LayoutParams srlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        srlp.bottomMargin = dp(14);
        mDisclaimerModalCard.addView(stepRow, srlp);

        LinearLayout headRow = new LinearLayout(this);
        headRow.setOrientation(LinearLayout.HORIZONTAL);
        headRow.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout headTextCol = new LinearLayout(this);
        headTextCol.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        hlp.setMarginEnd(dp(10));

        mModalHeaderTitle = new TextView(this);
        mModalHeaderTitle.setText("⚠️ 免责声明 (1/3)");
        mModalHeaderTitle.setTextColor(0xFFFFE4E6);
        mModalHeaderTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f);
        mModalHeaderTitle.setTypeface(Typeface.DEFAULT_BOLD);
        applyCrispShadow(mModalHeaderTitle, true);
        headTextCol.addView(mModalHeaderTitle);

        mModalHeaderSub = new TextView(this);
        mModalHeaderSub.setText("每个区块须独立弹窗阅读，不可跳过");
        mModalHeaderSub.setTextColor(0xF0F1F5F9);
        mModalHeaderSub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.6f);
        mModalHeaderSub.setPadding(0, dp(2), 0, 0);
        applyCrispShadow(mModalHeaderSub, false);
        headTextCol.addView(mModalHeaderSub);
        headRow.addView(headTextCol, hlp);

        mTimerBadge = new TextView(this);
        mTimerBadge.setText("10s");
        mTimerBadge.setTextColor(Color.WHITE);
        mTimerBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.2f);
        mTimerBadge.setTypeface(Typeface.DEFAULT_BOLD);
        mTimerBadge.setPadding(dp(12), dp(5), dp(12), dp(5));
        applyCrispShadow(mTimerBadge, true);
        mTimerBadgeGlass = LiquidGlassUi.SpecularGlassDrawable.clearDroplet(this, 999f, 0.92f, 0.16f, 0.32f, 0.22f);
        LiquidGlassUi.bindGlass(mTimerBadge, mScene, mTimerBadgeGlass, 2f);
        headRow.addView(mTimerBadge);
        mDisclaimerModalCard.addView(headRow);

        TextView redAlertStrip = new TextView(this);
        redAlertStrip.setText("⛔ 严正警告：Hook 注入 QQ 极易触发官方风控导致冻结或永久封号！请勿在主力大号使用！");
        redAlertStrip.setTextColor(Color.WHITE);
        redAlertStrip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.1f);
        redAlertStrip.setTypeface(Typeface.DEFAULT_BOLD);
        redAlertStrip.setLineSpacing(dp(2.2f), 1f);
        redAlertStrip.setPadding(dp(12), dp(8.5f), dp(12), dp(8.5f));
        applyCrispShadow(redAlertStrip, true);
        LiquidGlassUi.bindGlass(
                redAlertStrip, mScene,
                LiquidGlassUi.SpecularGlassDrawable.modalInner(this, 13f, 0.92f, 0.14f, 0.30f, 0.24f), 2f
        );
        LinearLayout.LayoutParams ralp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        ralp.topMargin = dp(11);
        mDisclaimerModalCard.addView(redAlertStrip, ralp);

        ScrollView clauseScroll = new ScrollView(this) {
            @Override
            protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
                int screenH = getResources().getDisplayMetrics().heightPixels;
                int maxH = Math.max(dp(180), (int) (screenH * 0.42f));
                int cappedSpec = MeasureSpec.makeMeasureSpec(maxH, MeasureSpec.AT_MOST);
                super.onMeasure(widthMeasureSpec, cappedSpec);
            }
        };
        mClauseScroll = clauseScroll;
        clauseScroll.setVerticalScrollBarEnabled(true);

        LinearLayout singleClauseBox = new LinearLayout(this);
        singleClauseBox.setOrientation(LinearLayout.VERTICAL);
        singleClauseBox.setPadding(dp(16), dp(15), dp(16), dp(16));
        LiquidGlassUi.bindGlass(
                singleClauseBox, mScene,
                LiquidGlassUi.SpecularGlassDrawable.modalInner(this, 18f, 0f, 0f, 0f, 0f), 2f
        );

        mModalClauseHeading = new TextView(this);
        mModalClauseHeading.setTextColor(0xFFFFCCD5);
        mModalClauseHeading.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.2f);
        mModalClauseHeading.setTypeface(Typeface.DEFAULT_BOLD);
        applyCrispShadow(mModalClauseHeading, true);
        singleClauseBox.addView(mModalClauseHeading);

        mModalClauseBody = new TextView(this);
        mModalClauseBody.setTextColor(Color.WHITE);
        mModalClauseBody.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.7f);
        mModalClauseBody.setLineSpacing(dp(4.6f), 1f);
        mModalClauseBody.setPadding(0, dp(9), 0, 0);
        applyCrispShadow(mModalClauseBody, false);
        singleClauseBox.addView(mModalClauseBody);

        clauseScroll.addView(singleClauseBox);

        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        slp.topMargin = dp(14);
        slp.bottomMargin = dp(16);
        mDisclaimerModalCard.addView(clauseScroll, slp);

        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);

        mModalExitOrCancelBtn = new TextView(this);
        mModalExitOrCancelBtn.setText("不同意并退出");
        mModalExitOrCancelBtn.setGravity(Gravity.CENTER);
        mModalExitOrCancelBtn.setTextColor(Color.WHITE);
        mModalExitOrCancelBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.2f);
        mModalExitOrCancelBtn.setTypeface(Typeface.DEFAULT_BOLD);
        applyCrispShadow(mModalExitOrCancelBtn, true);
        LiquidGlassUi.bindGlass(
                mModalExitOrCancelBtn, mScene,
                LiquidGlassUi.SpecularGlassDrawable.modalInner(this, 15f, 1f, 1f, 1f, 0.05f), 2f
        );
        attachPressFeedback(mModalExitOrCancelBtn);
        mModalExitOrCancelBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                cancelTimer();
                prefs.setDisclaimerAccepted(false);
                if (Build.VERSION.SDK_INT >= 21) {
                    finishAndRemoveTask();
                } else {
                    finish();
                }
            }
        });
        LinearLayout.LayoutParams elp = new LinearLayout.LayoutParams(0, dp(45), 1f);
        elp.setMarginEnd(dp(10));
        btnRow.addView(mModalExitOrCancelBtn, elp);

        mAgreeBtn = new TextView(this);
        mAgreeBtn.setGravity(Gravity.CENTER);
        mAgreeBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.2f);
        mAgreeBtn.setTypeface(Typeface.DEFAULT_BOLD);
        mAgreeBtn.setEnabled(false);
        applyCrispShadow(mAgreeBtn, true);
        mAgreeBtnGlass = LiquidGlassUi.SpecularGlassDrawable.modalInner(this, 15f, 0f, 0f, 0f, 0f);
        LiquidGlassUi.bindGlass(mAgreeBtn, mScene, mAgreeBtnGlass, 3f);
        attachPressFeedback(mAgreeBtn);
        mAgreeBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (!mAgreeBtn.isEnabled()) return;
                cancelTimer();
                if (mSequentialFlow && mActiveClauseIndex < CLAUSE_TITLES.length - 1) {
                    openDisclaimerBlockPopup(mActiveClauseIndex + 1, true);
                } else {
                    if (mSequentialFlow && mUiPrefs != null) {
                        mUiPrefs.setDisclaimerAccepted(true);
                    }
                    closeMandatoryDisclaimerModal();
                }
            }
        });
        btnRow.addView(mAgreeBtn, new LinearLayout.LayoutParams(0, dp(45), 1.42f));
        mDisclaimerModalCard.addView(btnRow);

        FrameLayout.LayoutParams mlp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
        );
        mlp.leftMargin = dp(20);
        mlp.rightMargin = dp(20);
        overlay.addView(mDisclaimerModalCard, mlp);
        return overlay;
    }

    private void openSequentialDisclaimerFlow() {
        openDisclaimerBlockPopup(0, true);
    }

    private void openDisclaimerBlockPopup(final int blockIndex, final boolean sequentialMode) {
        if (blockIndex < 0 || blockIndex >= CLAUSE_TITLES.length) return;
        cancelTimer();
        if (mQuickRebootOverlay != null && mQuickRebootOverlay.getVisibility() == View.VISIBLE) {
            mQuickRebootOverlay.setVisibility(View.GONE);
        }

        mModalLocked = true;
        mActiveClauseIndex = blockIndex;
        mSequentialFlow = sequentialMode;

        if (mBlurTargetStage != null && Build.VERSION.SDK_INT >= 31) {
            try {
                mBlurTargetStage.setRenderEffect(RenderEffect.createBlurEffect(dp(18), dp(18), Shader.TileMode.CLAMP));
            } catch (Throwable ignored) {
            }
        }

        final int humanNum = blockIndex + 1;
        final int total = CLAUSE_TITLES.length;
        final int reqSec = CLAUSE_DURATIONS_SEC[blockIndex];
        final long durationMs = reqSec * 1000L;

        if (mStepIndicatorPills != null) {
            for (int i = 0; i < mStepIndicatorPills.length; i++) {
                TextView p = mStepIndicatorPills[i];
                LiquidGlassUi.SpecularGlassDrawable g = mStepIndicatorGlass != null ? mStepIndicatorGlass[i] : null;
                if (sequentialMode && i < blockIndex) {
                    p.setText("✓ " + CLAUSE_TITLES[i].substring(0, 4));
                    p.setTextColor(0xFF86EFAC);
                    if (g != null) g.setTint(0.08f, 0.78f, 0.52f, 0.18f);
                } else if (i == blockIndex) {
                    p.setText(CLAUSE_SHORT_TAGS[i]);
                    p.setTextColor(Color.WHITE);
                    if (g != null) g.setTint(0.92f, 0.16f, 0.32f, 0.26f);
                } else {
                    p.setText(CLAUSE_SHORT_TAGS[i]);
                    p.setTextColor(0xC8F1F5F9);
                    if (g != null) g.setTint(0f, 0f, 0f, 0f);
                }
            }
        }

        mModalHeaderTitle.setText("⚠️ 免责声明 · 第 " + humanNum + "/" + total + " 项");
        mModalHeaderSub.setText(sequentialMode
                ? ("当前第 " + humanNum + "/" + total + " 项 · 本项须独立阅读 " + reqSec + " 秒")
                : ("独立区块强制阅读模式（第 " + humanNum + " 项 · " + reqSec + " 秒倒计时）"));

        mModalClauseHeading.setText(humanNum + ". " + CLAUSE_TITLES[blockIndex]);
        mModalClauseBody.setText(CLAUSE_BODIES[blockIndex]);
        if (mClauseScroll != null) {
            mClauseScroll.scrollTo(0, 0);
        }

        if (mModalExitOrCancelBtn != null) {
            boolean isReviewAfterAccept = !sequentialMode && mUiPrefs != null && mUiPrefs.isDisclaimerAccepted();
            mModalExitOrCancelBtn.setText(isReviewAfterAccept ? "撤销同意并退出" : "不同意并退出");
        }
        mDisclaimerOverlay.setVisibility(View.VISIBLE);
        if (mScene != null) mScene.setModalActive(true);
        syncPredictiveBackCallback();

        if (mDisclaimerModalCard != null) {
            mDisclaimerModalCard.animate().cancel();
            mDisclaimerModalCard.setAlpha(0f);
            mDisclaimerModalCard.setScaleX(0.91f);
            mDisclaimerModalCard.setScaleY(0.91f);
            mDisclaimerModalCard.animate()
                    .alpha(1f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(230L)
                    .setInterpolator(new DecelerateInterpolator())
                    .start();
        }

        mAgreeBtn.setEnabled(false);
        mAgreeBtn.setText("请阅读第 " + humanNum + "/" + total + " 项 (" + reqSec + "s)");
        mAgreeBtn.setTextColor(0xB8F1F5F9);
        if (mAgreeBtnGlass != null) {
            mAgreeBtnGlass.setTint(0f, 0f, 0f, 0f);
        }
        mTimerBadge.setText(reqSec + "s");
        mTimerBadge.setTextColor(Color.WHITE);
        if (mTimerBadgeGlass != null) {
            mTimerBadgeGlass.setTint(0.92f, 0.16f, 0.32f, 0.22f);
        }

        mCountdownTimer = new CountDownTimer(durationMs, 200L) {
            @Override
            public void onTick(long millisUntilFinished) {
                int sec = Math.max(1, (int) Math.ceil(millisUntilFinished / 1000.0));
                mAgreeBtn.setText("请阅读第 " + humanNum + "/" + total + " 项 (" + sec + "s)");
                mTimerBadge.setText(sec + "s");
            }

            @Override
            public void onFinish() {
                mAgreeBtn.setEnabled(true);
                if (sequentialMode && blockIndex >= 0 && blockIndex < CLAUSE_AGREE_LABELS.length) {
                    mAgreeBtn.setText(CLAUSE_AGREE_LABELS[blockIndex]);
                } else {
                    mAgreeBtn.setText("已知晓风险并同意本项");
                }
                mAgreeBtn.setTextColor(Color.WHITE);
                if (mAgreeBtnGlass != null) {
                    mAgreeBtnGlass.setTint(1f, 1f, 1f, 0.18f);
                }
                mTimerBadge.setText("已满" + reqSec + "s");
                mTimerBadge.setTextColor(0xFF86EFAC);
                if (mTimerBadgeGlass != null) {
                    mTimerBadgeGlass.setTint(0.08f, 0.78f, 0.52f, 0.20f);
                }
            }
        }.start();
    }

    private void closeMandatoryDisclaimerModal() {
        mModalLocked = false;
        if (mBlurTargetStage != null && Build.VERSION.SDK_INT >= 31) {
            try {
                mBlurTargetStage.setRenderEffect(null);
            } catch (Throwable ignored) {
            }
        }
        if (mDisclaimerOverlay != null) {
            mDisclaimerOverlay.setVisibility(View.GONE);
        }
        if (mScene != null) {
            mScene.setModalActive(false);
        }
        syncPredictiveBackCallback();
    }

    private void cancelTimer() {
        if (mCountdownTimer != null) {
            mCountdownTimer.cancel();
            mCountdownTimer = null;
        }
    }

    private void addGroupHeader(LinearLayout parent, String title, int color) {
        TextView tv = new TextView(this);
        tv.setText(title);
        tv.setTextColor(color);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.4f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setPadding(0, 0, 0, dp(7));
        applyCrispShadow(tv, true);
        parent.addView(tv);
    }

    private void addGuideStep(LinearLayout parent, String num, String title, String desc, boolean showDivider) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setClipChildren(false);
        row.setPadding(0, dp(11), 0, dp(11));

        TextView badge = new TextView(this);
        badge.setText(num);
        badge.setGravity(Gravity.CENTER);
        badge.setTextColor(Color.WHITE);
        badge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.8f);
        badge.setTypeface(Typeface.DEFAULT_BOLD);
        applyCrispShadow(badge, true);
        LiquidGlassUi.bindGlass(
                badge, mScene,
                LiquidGlassUi.SpecularGlassDrawable.clearDroplet(this, 10f), 3f
        );
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(dp(27), dp(27));
        blp.topMargin = dp(2);
        blp.setMarginEnd(dp(12));
        row.addView(badge, blp);

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);

        TextView t = new TextView(this);
        t.setText(title);
        t.setTextColor(Color.WHITE);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        applyCrispShadow(t, true);
        col.addView(t);

        TextView d = new TextView(this);
        d.setText(desc);
        d.setTextColor(0xFAF8FAFC);
        d.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        d.setLineSpacing(dp(3.4f), 1f);
        d.setPadding(0, dp(4), 0, 0);
        applyCrispShadow(d, false);
        col.addView(d);

        row.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        parent.addView(row);

        if (showDivider) {
            View div = new View(this);
            div.setBackgroundColor(0x22FFFFFF);
            parent.addView(div, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(0.8f))));
        }
    }

    private void addInteractiveClauseCard(LinearLayout parent, int index, View.OnClickListener onClick) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(14), dp(13), dp(14), dp(13));
        LiquidGlassUi.bindGlass(
                box, mScene,
                LiquidGlassUi.SpecularGlassDrawable.innerCapsule(this, 18f, 0.92f, 0.16f, 0.32f, 0.08f), 3f
        );
        attachPressFeedback(box);
        box.setOnClickListener(onClick);

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);

        TextView title = new TextView(this);
        title.setText((index + 1) + ". " + CLAUSE_TITLES[index]);
        title.setTextColor(0xFFFFCCD5);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.8f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        applyCrispShadow(title, true);
        head.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView tag = new TextView(this);
        tag.setText("独立弹窗 " + CLAUSE_DURATIONS_SEC[index] + "s");
        tag.setTextColor(Color.WHITE);
        tag.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.8f);
        tag.setTypeface(Typeface.DEFAULT_BOLD);
        tag.setPadding(dp(9), dp(2.5f), dp(9), dp(2.5f));
        applyCrispShadow(tag, true);
        LiquidGlassUi.bindGlass(
                tag, mScene,
                LiquidGlassUi.SpecularGlassDrawable.clearDroplet(this, 999f, 0.92f, 0.14f, 0.30f, 0.24f), 2f
        );
        head.addView(tag);
        box.addView(head);

        TextView body = new TextView(this);
        body.setText(CLAUSE_BODIES[index]);
        body.setTextColor(0xFCF8FAFC);
        body.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        body.setLineSpacing(dp(3.5f), 1f);
        body.setPadding(0, dp(7), 0, 0);
        applyCrispShadow(body, false);
        box.addView(body);

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        lp.bottomMargin = dp(10);
        parent.addView(box, lp);
    }

    private static void attachPressFeedback(final View view) {
        if (view == null) return;
        view.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent event) {
                int act = event.getActionMasked();
                if (act == MotionEvent.ACTION_DOWN) {
                    v.animate().scaleX(0.98f).scaleY(0.98f).setDuration(110L).start();
                } else if (act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_CANCEL) {
                    v.animate().scaleX(1f).scaleY(1f).setDuration(200L)
                            .setInterpolator(new OvershootInterpolator(1.3f)).start();
                }
                return false;
            }
        });
    }

    private LinearLayout.LayoutParams cardLayoutParams(int bottomMarginPx) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        lp.bottomMargin = bottomMarginPx;
        return lp;
    }

    private static final class LocalUiPrefs {
        private final SharedPreferences mSp;

        LocalUiPrefs(Context ctx) {
            SharedPreferences sp = null;
            try {
                sp = ctx.getSharedPreferences(ReplyProtocol.LOCAL_UI_PREF, Context.MODE_PRIVATE);
            } catch (Throwable ignored) {
            }
            mSp = sp;
        }

        boolean isDisclaimerAccepted() {
            try {
                return mSp != null && mSp.getBoolean(ReplyProtocol.KEY_DISCLAIMER_ACCEPTED, false);
            } catch (Throwable ignored) {
                return false;
            }
        }

        void setDisclaimerAccepted(boolean val) {
            try {
                if (mSp != null) {
                    mSp.edit().putBoolean(ReplyProtocol.KEY_DISCLAIMER_ACCEPTED, val).apply();
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private int getSystemDimenPx(String name) {
        try {
            int resId = getResources().getIdentifier(name, "dimen", "android");
            return resId > 0 ? getResources().getDimensionPixelSize(resId) : 0;
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private int dp(float v) {
        return LiquidGlassUi.dp(this, v);
    }

    @SuppressWarnings("deprecation")
    private void setupEdgeToEdgeBars() {
        try {
            Window w = getWindow();
            if (w == null) return;
            w.setStatusBarColor(Color.TRANSPARENT);
            w.setNavigationBarColor(Color.TRANSPARENT);
            if (Build.VERSION.SDK_INT >= 29) {
                w.setStatusBarContrastEnforced(false);
                w.setNavigationBarContrastEnforced(false);
            }
            if (Build.VERSION.SDK_INT >= 30) {
                w.setDecorFitsSystemWindows(false);
            } else {
                w.getDecorView().setSystemUiVisibility(
                        View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                );
            }
            enforceDarkBarAppearance();
        } catch (Throwable ignored) {
        }
    }

    @SuppressWarnings("deprecation")
    private void enforceDarkBarAppearance() {
        try {
            Window w = getWindow();
            if (w == null) return;
            View decor = w.getDecorView();
            if (Build.VERSION.SDK_INT >= 30) {
                int mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                        | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                WindowInsetsController winCtrl = w.getInsetsController();
                if (winCtrl != null) {
                    winCtrl.setSystemBarsAppearance(0, mask);
                }
                if (decor != null) {
                    WindowInsetsController decorCtrl = decor.getWindowInsetsController();
                    if (decorCtrl != null) {
                        decorCtrl.setSystemBarsAppearance(0, mask);
                    }
                }
            }
            if (decor != null) {
                int vis = decor.getSystemUiVisibility();
                vis &= ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                if (Build.VERSION.SDK_INT >= 26) {
                    vis &= ~View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
                }
                decor.setSystemUiVisibility(vis);
            }
        } catch (Throwable ignored) {
        }
    }
}

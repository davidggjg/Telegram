package org.telegram.ui;

import android.content.ComponentName;
import android.content.Context;
import android.content.pm.PackageManager;

import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.R;

public class LauncherIconController {
    // Disabled by default; an existing launcher override can keep one active across an update.
    private static final String[] RETIRED_ALIASES = {
            "DarkBlueIcon", "GoogleIcon", "ColorfulIcon", "DarkGreenIcon", "NeonIcon", "NielloIcon", "BlueIcon", "BlurBlueIcon", "ImprintIcon"
    };

    public static void tryFixLauncherIconIfNeeded() {
        LauncherIcon active = null;
        for (LauncherIcon icon : LauncherIcon.values()) {
            if (isEnabled(icon)) {
                active = icon;
                break;
            }
        }
        if (active == null) {
            setIcon(LauncherIcon.BRAND);
        }
        // Restore a visible launcher before retiring the previous entry.
        Context ctx = ApplicationLoader.applicationContext;
        PackageManager pm = ctx.getPackageManager();
        for (String key : RETIRED_ALIASES) {
            ComponentName component = new ComponentName(ctx.getPackageName(), "org.telegram.messenger." + key);
            if (pm.getComponentEnabledSetting(component) == PackageManager.COMPONENT_ENABLED_STATE_ENABLED) {
                pm.setComponentEnabledSetting(component, PackageManager.COMPONENT_ENABLED_STATE_DEFAULT, PackageManager.DONT_KILL_APP);
            }
        }
    }

    public static boolean isEnabled(LauncherIcon icon) {
        Context ctx = ApplicationLoader.applicationContext;
        int i = ctx.getPackageManager().getComponentEnabledSetting(icon.getComponentName(ctx));
        return i == PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                || (i == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT && icon == LauncherIcon.BRAND);
    }

    public static void setIcon(LauncherIcon icon) {
        Context ctx = ApplicationLoader.applicationContext;
        PackageManager pm = ctx.getPackageManager();
        // Keep a launcher entry available throughout the switch.
        int state = icon == LauncherIcon.BRAND ? PackageManager.COMPONENT_ENABLED_STATE_DEFAULT : PackageManager.COMPONENT_ENABLED_STATE_ENABLED;
        pm.setComponentEnabledSetting(icon.getComponentName(ctx), state, PackageManager.DONT_KILL_APP);
        for (LauncherIcon i : LauncherIcon.values()) {
            if (i != icon && isEnabled(i)) {
                pm.setComponentEnabledSetting(i.getComponentName(ctx), PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP);
            }
        }
    }

    public enum LauncherIcon {
        // Same component names as every earlier VortexGram build, so home screen shortcuts survive the update.
        BRAND("DefaultIcon", R.drawable.icon_7_background_sa, R.mipmap.icon_7_foreground_sa, R.string.AppIconVortexBlue),
        VORTEX_GLASS("VortexGlassIcon", R.drawable.icon_8_background_sa, R.mipmap.icon_8_foreground_sa, R.string.AppIconVortexGlass),
        VORTEX_GOLD("VortexGoldIcon", R.drawable.icon_9_background_sa, R.mipmap.icon_9_foreground_sa, R.string.AppIconVortexGold),
        VORTEX_PURPLE("VortexPurpleIcon", R.drawable.icon_10_background_sa, R.mipmap.icon_10_foreground_sa, R.string.AppIconVortexPurple),
        VORTEX_NEON("VortexNeonIcon", R.drawable.icon_11_background_sa, R.mipmap.icon_11_foreground_sa, R.string.AppIconVortexNeon),
        VORTEX_MONO("VortexMonoIcon", R.drawable.icon_12_background_sa, R.mipmap.icon_12_foreground_sa, R.string.AppIconVortexMono),
        TELEGRAM("TelegramIcon", R.drawable.icon_background, R.mipmap.icon_foreground, R.string.AppIconTelegram),
        VINTAGE("VintageIcon", R.drawable.icon_6_background_sa, R.mipmap.icon_6_foreground_sa, R.string.AppIconVintage),
        AQUA("AquaIcon", R.drawable.icon_4_background_sa, R.mipmap.icon_foreground_sa, R.string.AppIconAqua),
        PREMIUM("PremiumIcon", R.drawable.icon_3_background_sa, R.mipmap.icon_3_foreground_sa, R.string.AppIconPremium),
        TURBO("TurboIcon", R.drawable.icon_5_background_sa, R.mipmap.icon_5_foreground_sa, R.string.AppIconTurbo),
        NOX("NoxIcon", R.mipmap.icon_2_background_sa, R.mipmap.icon_foreground_sa, R.string.AppIconNox);

        public final String key;
        public final int background;
        public final int foreground;
        public final int title;
        public final boolean premium;

        private ComponentName componentName;

        public ComponentName getComponentName(Context ctx) {
            if (componentName == null) {
                componentName = new ComponentName(ctx.getPackageName(), "org.telegram.messenger." + key);
            }
            return componentName;
        }

        LauncherIcon(String key, int background, int foreground, int title) {
            this(key, background, foreground, title, false);
        }

        LauncherIcon(String key, int background, int foreground, int title, boolean premium) {
            this.key = key;
            this.background = background;
            this.foreground = foreground;
            this.title = title;
            this.premium = premium;
        }
    }
}

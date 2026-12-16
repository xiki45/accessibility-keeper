package com.accessibilitymanager;

import android.app.Application;

import androidx.appcompat.app.AppCompatDelegate;

import com.google.android.material.color.DynamicColors;

/**
 * 应用入口：初始化日夜模式与 Material You 动态取色（DynamicColors）。
 */
public class KeeperApp extends Application {

    @Override
    public void onCreate() {
        super.onCreate();
        applyNightMode(new Prefs(this).night());
        DynamicColors.applyToActivitiesIfAvailable(this);
    }

    static void applyNightMode(int nightPref) {
        int mode;
        if (nightPref == Monet.NIGHT_LIGHT) {
            mode = AppCompatDelegate.MODE_NIGHT_NO;
        } else if (nightPref == Monet.NIGHT_DARK) {
            mode = AppCompatDelegate.MODE_NIGHT_YES;
        } else {
            mode = AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM;
        }
        AppCompatDelegate.setDefaultNightMode(mode);
    }
}

package com.elscamera.app;

import android.app.Application;

public class ElsApplication extends Application {
    @Override
    public void onCreate() {
        super.onCreate();
        ElsDiagnostics.init(this); // the log, and crashes
    }
}

package com.github.tvbox.osc.base;
import java.io.File;
public class App {
    private static final App INSTANCE = new App();
    public static App getInstance() { return INSTANCE; }
    public File getFilesDir() { return new File(System.getProperty("java.io.tmpdir")); }
}

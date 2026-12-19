package android.content;
/** Мінімальна заглушка Android Context для запуску чистого JVM-коду (не частина застосунку). */
public abstract class Context {
    public static final int MODE_PRIVATE = 0;
    public abstract java.io.File getFilesDir();
    public abstract SharedPreferences getSharedPreferences(String name, int mode);
    public Context getApplicationContext() { return this; }
}

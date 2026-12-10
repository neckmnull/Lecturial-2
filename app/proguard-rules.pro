# Keep rules are intentionally minimal. Room and kotlinx.serialization publish
# their own consumer rules; application code should remain shrinkable.

# Release logcat keeps only warnings and errors (docs/SECURITY.md): the navigator's
# info logs carry positions and routes. R8 runs over the :navigator module here too.
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
    public static int i(...);
}

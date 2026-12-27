# Keep Android services invoked reflectively by the OS
-keep class io.github.shorelinedev.chronos.ChronosJobService { <init>(); }
-keep class io.github.shorelinedev.chronos.foreground.ChronosForegroundService { <init>(); }

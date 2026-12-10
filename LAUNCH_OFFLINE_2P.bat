@echo off
setlocal
cd /d "%~dp0"

if not exist "offline\build\offline-agent.jar" (
  echo [Offline 2P] First-time build...
  call "offline\build.bat"
  if errorlevel 1 (
    pause
    exit /b 1
  )
)

".\jdk\bin\java.exe" ^
  --module-path ".\jdk\jfx\lib" ^
  --add-modules javafx.controls,javafx.swing,javafx.web,java.compiler,java.desktop,java.instrument,java.net.http ^
  --add-exports java.base/jdk.internal.org.objectweb.asm=ALL-UNNAMED ^
  -Dfile.encoding=UTF-8 ^
  -Dsun.stdout.encoding=UTF-8 ^
  -Dsun.stderr.encoding=UTF-8 ^
  -cp "offline\build\offline-agent.jar;OpenBatoru.jar" ^
  offline.launcher.OfflineLauncherApp
exit /b %ERRORLEVEL%

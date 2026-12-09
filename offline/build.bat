@echo off
setlocal
cd /d "%~dp0.."

if not exist "offline\build\classes" mkdir "offline\build\classes"

echo [Offline Build] Compiling offline agent, server, and launcher...
".\jdk\bin\javac.exe" ^
  --module-path ".\jdk\jfx\lib" ^
  --add-modules javafx.controls,javafx.swing,javafx.web,java.compiler,java.desktop,java.instrument ^
  --add-exports java.base/jdk.internal.org.objectweb.asm=ALL-UNNAMED ^
  -encoding UTF-8 ^
  -cp "OpenBatoru.jar" ^
  -d "offline\build\classes" ^
  offline\src\offline\common\*.java ^
  offline\src\offline\ai\*.java ^
  offline\src\offline\agent\*.java ^
  offline\src\offline\server\*.java ^
  offline\src\offline\launcher\*.java

if errorlevel 1 (
  echo [Offline Build] Compilation FAILED!
  exit /b 1
)

echo Manifest-Version: 1.0> offline\build\AGENT_MANIFEST.MF
echo Premain-Class: offline.agent.OfflineAgent>> offline\build\AGENT_MANIFEST.MF
echo Can-Retransform-Classes: false>> offline\build\AGENT_MANIFEST.MF
echo.>> offline\build\AGENT_MANIFEST.MF

echo [Offline Build] Packaging offline-agent.jar...
".\jdk\bin\jar.exe" cfm "offline\build\offline-agent.jar" "offline\build\AGENT_MANIFEST.MF" -C "offline\build\classes" .

if errorlevel 1 (
  echo [Offline Build] Packaging FAILED!
  exit /b 1
)

echo [Offline Build] SUCCESS! Output: offline\build\offline-agent.jar
exit /b 0

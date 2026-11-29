@echo off
rem Build SoulMate in the workspace copy (does not touch C:\love-agent\android)
rem Usage: build-ws.bat assembleDebug   |   build-ws.bat compileDebugKotlin
rem
rem WS is derived from this script's location, so the file carries no absolute
rem user path. Toolchain is pinned unconditionally: an inherited JAVA_HOME may
rem point at a Java 8 JVM, which AGP refuses.
set JAVA_HOME=C:\love-agent\build-env\jdk\jdk-17.0.21.1+2
set ANDROID_HOME=C:\love-agent\build-env\sdk
set ANDROID_SDK_ROOT=%ANDROID_HOME%
set WS=%~dp0..
set TMP=%WS%\takeover-tmp\tmp
set TEMP=%WS%\takeover-tmp\tmp
set GRADLE_USER_HOME=%WS%\takeover-tmp\gradle-home
rem AGP writes debug.keystore.lock next to the keystore; ~/.android is outside the sandbox,
rem so point it at a copy of the same keystore (same signing key as the installed app).
set ANDROID_USER_HOME=%WS%\takeover-tmp\android-home
set PATH=%JAVA_HOME%\bin;%PATH%
cd /d %WS%\soulmate-work
C:\love-agent\build-env\gradle-dist\gradle-8.9\bin\gradle.bat %* --no-daemon --console=plain

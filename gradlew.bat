@echo off
rem ============================================================================
rem NMLite gradlew.bat — Windows 构建入口
rem ----------------------------------------------------------------------------
rem 与同目录的 gradlew（bash 版）配套。两者的差别是【刻意的】：
rem
rem   gradlew      额外把 GRADLE_USER_HOME 重定向到工作区内的 .gradle-home。
rem                原因：那台 Linux 开发机的 %HOME%/.gradle 是只读文件系统，
rem                不重定向的话 Gradle 连 native 库的锁文件都建不了，
rem                报出的却是 "Failed to load native library" 这种误导性错误。
rem
rem   gradlew.bat  【不】做这个重定向。Windows 上 %USERPROFILE%\.gradle 正常
rem                可写；强行重定向只会让首次构建把依赖全部重新下载一遍。
rem                若你确实想重定向，自行设置 GRADLE_USER_HOME 环境变量即可
rem                —— 本脚本会尊重它。
rem
rem 用法：
rem   gradlew.bat build --offline
rem   gradlew.bat :app:run --args="plugins list"
rem   gradlew.bat :plugin-loader:loaderTest
rem ============================================================================
setlocal

if "%NMLITE_GRADLE_VERSION%"=="" set "NMLITE_GRADLE_VERSION=9.7.1"

if "%GRADLE_USER_HOME%"=="" (
  set "GUH=%USERPROFILE%\.gradle"
) else (
  set "GUH=%GRADLE_USER_HOME%"
)

set "GRADLE_BIN="

rem --- 1. 已解压的 Gradle 发行版（Gradle 官方 wrapper 的缓存布局）---
call :probe "%GUH%\wrapper\dists\gradle-%NMLITE_GRADLE_VERSION%-bin"
if not defined GRADLE_BIN call :probe "%USERPROFILE%\.gradle\wrapper\dists\gradle-%NMLITE_GRADLE_VERSION%-bin"

rem --- 2. PATH 上的 gradle ---
if not defined GRADLE_BIN (
  for /f "delims=" %%F in ('where gradle.bat 2^>nul') do (
    if not defined GRADLE_BIN set "GRADLE_BIN=%%F"
  )
)

if not defined GRADLE_BIN (
  echo [gradlew] 找不到 Gradle %NMLITE_GRADLE_VERSION% 发行版。 1>&2
  echo. 1>&2
  echo 已查找位置： 1>&2
  echo   %GUH%\wrapper\dists\gradle-%NMLITE_GRADLE_VERSION%-bin 1>&2
  echo   %USERPROFILE%\.gradle\wrapper\dists\gradle-%NMLITE_GRADLE_VERSION%-bin 1>&2
  echo   PATH 上的 gradle 1>&2
  echo. 1>&2
  echo 处理方式（任选其一）： 1>&2
  echo   1. 已装 Gradle：把它的 bin 目录加进 PATH 1>&2
  echo   2. 换一个已缓存的版本： 1>&2
  echo        set NMLITE_GRADLE_VERSION=9.5.1   然后重跑本脚本 1>&2
  echo   3. 下载分发包（需联网）： 1>&2
  echo        https://services.gradle.org/distributions/gradle-%NMLITE_GRADLE_VERSION%-bin.zip 1>&2
  exit /b 1
)

echo [gradlew] gradle    = %GRADLE_BIN% 1>&2
echo [gradlew] user home = %GUH% 1>&2

call "%GRADLE_BIN%" %*
exit /b %ERRORLEVEL%

rem ----------------------------------------------------------------------------
rem 子过程：在给定目录树下递归找 gradle.bat
rem 用 if not defined 而不是延迟展开：它是运行期判断，循环里也能正确短路。
rem ----------------------------------------------------------------------------
:probe
if "%~1"=="" exit /b 0
if not exist "%~1" exit /b 0
for /f "delims=" %%F in ('dir /b /s "%~1\gradle.bat" 2^>nul') do (
  if not defined GRADLE_BIN set "GRADLE_BIN=%%F"
)
exit /b 0

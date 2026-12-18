#!/usr/bin/env bash
# 隔离构建环境：所有工具链都放在 $DEV_ENV（默认 $HOME/dev-env），不改系统环境变量。
# 用法：source scripts/env.sh
DEV_ENV="${DEV_ENV:-$HOME/dev-env}"
export JAVA_HOME="$DEV_ENV/jdk-17"
export ANDROID_HOME="$DEV_ENV/android-sdk"
export ANDROID_SDK_ROOT="$ANDROID_HOME"
export GRADLE_USER_HOME="$DEV_ENV/gradle-home"
export GRADLE_HOME="$DEV_ENV/gradle-8.7"
export PATH="$JAVA_HOME/bin:$GRADLE_HOME/bin:$ANDROID_HOME/platform-tools:$PATH"

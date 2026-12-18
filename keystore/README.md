# 签名 keystore 说明

项目统一使用原 Windows 开发机的 debug keystore（与 v0.17 及更早版本发布包一致，来自 `C:\Users\jzy\.android\debug.keystore`），以保证覆盖安装时签名一致。

**私钥文件不入库**（仓库是公开的）。keystore 与 `keystore.properties` 均放在仓库外 / 不入库：

- 本机 keystore 路径：`~/dev-env/keystore/debug.keystore`
- 项目根目录的 `keystore.properties`（已加入 `.gitignore`）指向该文件：

```properties
storeFile=/home/jzy/dev-env/keystore/debug.keystore
storePassword=android
keyAlias=androiddebugkey
keyPassword=android
```

- alias：`androiddebugkey`
- storePassword / keyPassword：`android`
- 证书 SHA-256：`7C:D4:4D:AD:D2:82:62:76:23:3D:0B:F6:7F:BD:9B:AB:3D:37:59:BD:38:D6:29:D6:25:44:8F:B2:13:7E:06:FC`

`app/build.gradle.kts` 会读取 `keystore.properties` 并让 debug 构建固定使用该 keystore；没有 `keystore.properties` 时退回系统默认 debug 签名（可能与手机现有安装不兼容）。

换机器构建时，把原 `debug.keystore` 放到任意位置，并在项目根目录创建同样格式的 `keystore.properties` 即可。请勿替换或删除这把 keystore，否则手机无法覆盖安装更新。

---
description: 旅游宝项目发版自动化规则：每次改完代码并通过测试后，自动升级版本号、更新 README 日志、提交推送到 main 并同步 Gitee Releases。
---

# 旅游宝自动发版规则

在本仓库（`d:\code\66`）中，每次完成代码修改后，必须按以下流程自动收尾，无需再次询问用户是否提交/发版/同步：

1. **先验证测试**：运行 `.\gradlew.bat testDebugUnitTest --console=plain`，确保编译与全部单元测试通过。
2. **升级版本号**：在 `app/build.gradle.kts` 中将 `versionCode` 加 `1`，`versionName` 补丁号加 `1`（例如 `0.9.129` -> `0.9.130`）。
3. **同步更新日志**：在 `README.md` 的 `## 📜 更新日志` 最顶部追加本次新版本的简明中文变更说明。
4. **精准提交并推送**：仅 `git add` 本次实际修改和新增的源码、测试、版本号及文档文件（严禁误提交 `build_dist/`、截图 `*.png/*.jpeg`、`ui*.xml`、`.workbuddy*` 等临时文件），提交并 `git push origin main`。
5. **等待 GitHub Release 并同步 Gitee**：
   - 使用 `gh run list --repo jingrongx/66 --workflow release.yml --limit 3` 获取最新 `runId`；
   - 执行 `gh run watch <runId> --repo jingrongx/66 --exit-status --interval 15` 等待构建完成；
   - 成功后运行 `python tools/sync_gitee_release.py v<versionName>` 将 APK 资产同步至 Gitee Releases，并把下载链接反馈给用户。

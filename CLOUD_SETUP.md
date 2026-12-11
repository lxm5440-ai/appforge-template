# 云盘同步说明（QQ微云 / 谷歌云盘可选）

App 顶部「云端登录」里二选一，记录存为同步文件 oral-records.json。

## 谷歌云盘（自动同步）
1. 打开 https://console.cloud.google.com 建项目，启用 Google Drive API。
2. OAuth 同意屏幕选外部，测试用户加自己的谷歌邮箱。
3. 建 OAuth 客户端（Web 应用），已授权重定向 URI 填：https://localhost/
4. 把 Client ID 填进 App，点「登录谷歌云盘」授权。之后改记录约3秒自动同步；换手机填同一 Client ID 登录即可。授权约1小时过期，过期重新点登录。

## QQ微云（文件同步）
QQ微云没有对个人开放的同步接口，所以用文件方式：
- 导出：点「导出到QQ微云」，把 oral-records.json 保存/分享到微云或QQ文件助手。
- 恢复：换手机点「从文件导入」，选那个文件，记录自动合并（按 id 去重）。
- 建议定期导出一份留底。

未登录/未同步时保持本地模式，CSV 导入导出不变。

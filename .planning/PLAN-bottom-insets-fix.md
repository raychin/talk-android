# 底部导航栏遮挡修复计划

> 底部导航栏（三键/手势）开启时，图片选取页面底部被遮挡的问题修复

---

## 一、问题根因

**`PictureSelectorSupporterActivity`（图片选取）不继承 BaseActivity**，不受 `initSystemBars()` 保护。

Android 16（API 36）系统强制 edge-to-edge 模式，内容绘制到导航栏下方，但该 Activity 内部 `ImmersiveManager` 只设置了系统栏颜色，没有处理底部 inset padding。同时 `ImmersiveManager` 还调用了 `setFitsSystemWindows(false)`，取消了布局中 `fitsSystemWindows="true"` 的效果。

其他页面（会话列表、聊天页面等）通过 `BaseActivity.initSystemBars()` 或自身的 inset 处理已经正确适配，**不受影响**。

---

## 二、受影响页面

| # | 页面 | Activity | 原因 | 处理方案 |
|---|------|---------|------|---------|
| 1 | 图片选取 | `PictureSelectorSupporterActivity` | 不继承 BaseActivity，ImmersiveManager 只设颜色不处理 padding | 新增 `applySystemBarInsets()` |

**不需要改动**的页面：ConversationsListActivity、ChatActivity、SettingsActivity 等所有其他页面——Android 16 上均已正确适配。

---

## 三、修改清单

**只需改 1 个文件。**

### `PictureSelectorSupporterActivity.java`

**路径**：`picture-selector/src/main/java/com/lib/picture_selector/basic/PictureSelectorSupporterActivity.java`

**改动点 1**：`onCreate()` 中 `setContentView()` 之后新增 `applySystemBarInsets()` 调用

```java
@Override
protected void onCreate(@Nullable Bundle savedInstanceState) {
    super.onCreate(savedInstanceState);
    immersive();
    setContentView(R.layout.ps_activity_container);
    setupFragment();
    applySystemBarInsets();  // 新增
}
```

**改动点 2**：增加 import

```java
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
```

**改动点 3**：新增 `applySystemBarInsets()` 方法

```java
private void applySystemBarInsets() {
    View rootView = findViewById(R.id.support_container);
    if (rootView != null) {
        ViewCompat.setOnApplyWindowInsetsListener(rootView, (view, insets) -> {
            int bottomInset = insets.getInsets(
                    WindowInsetsCompat.Type.systemBars() |
                            WindowInsetsCompat.Type.displayCutout()
            ).bottom;
            view.setPadding(0, 0, 0, bottomInset);
            return insets;
        });
        ViewCompat.requestApplyInsets(rootView);
    }
}
```

---

## 四、不改的文件

| 文件 | 原因 |
|------|------|
| `BaseActivity.kt` | 其他 16 个 BaseActivity 子类在 Android 16 上已正确适配 |
| `ChatActivity.kt` | 聊天页面有自己的 inset 处理，Android 16 上已正常 |
| `picture-editor` | 无独立 Activity |
| `image-picker-editor` | 未参与构建 |
| `multimedia` | 无独立 Activity |
| `ImmersiveManager.java` | 第三方库内部代码，已通过 Activity 层绕过 |

---

## 五、验证清单

| # | 验证项 | 预期结果 |
|---|--------|---------|
| 1 | 编译全部通过 | `./gradlew assembleClpsDebug` 通过 |
| 2 | Android 16 三键导航栏下打开图片选取 | 底部"确定/预览"按钮不被导航栏遮挡 |
| 3 | Android 16 手势导航栏下打开图片选取 | 同样不被遮挡 |
| 4 | API 26-34 设备打开图片选取 | 无回归问题 |
| 5 | 其他页面（会话列表、聊天等） | 无变化 |

# 插件管理 Rime Lua 扩展（1.16.13 新增）

为「输入增强」这类插件补上的宿主能力。插件仍是普通 `.xipk`，业务逻辑在插件和同步进 Rime 的 Lua 里；宿主只提供文件、方案、部署和大写键路由这几样原语。

## 声明

```yaml
capabilities:
  rime: true
```

未声明时 `host.rime` 不存在，和 `host.http`/`host.clipboard` 一样按能力门禁注入。

## host.rime

- `list(path)`、`read(path)`、`write(path, text)`、`delete(path)`、`exists(path)`、`mkdir(path)`：只允许 Rime 用户目录（`files/rime`）内的相对路径，不能越界。`list("")` 列根目录。
- `schemas()`：已安装方案 `{ id, name, language, enabled }`。
- `deploy()`：在宿主后台线程排队执行一次 `RimeConfigHelper.redeploy`（完整重新部署），不阻塞插件。
- `setCapitalsMode(schemaId, mode)`：mode 为 `off` / `candidate`（有候选时才送）/ `always`。
  用于让上滑/大写锁定输入的 A-Z 进 Rime，交给方案的 Lua 处理器做重复、插入重复等转换。
- `setCommitChars(schemaId, chars)`：有候选时，把这些单个字符（如 `"0123456789[]"`）从上滑、
  数字行、长按改为送进 Rime，而不是在 `onCommitText` 里直接当字面上屏；空串关闭。
  定位补码用它接管 1/4/5/6/7（2/3 仍按方案规则选词），以词定字用它接管 `[` `]`。
- `setPreeditCursor(schemaId, enabled)`：为该方案打开/关闭预编辑编码里的 CyIME 自绘光标（闪烁竖线）。
  适用于外部/自定义方案（如冰雪四拼）里通过 `context:highlight()`、`caret_pos` 或定位补码移动过光标的情况；
  可编辑拼音/笔画方案已有自己的编辑光标，不重复显示。独立于其他功能开关，关掉插件功能后仍保持该方案的设置，直到插件显式设为 false。
- `folder.list(uri)`、`folder.read(uri, name)`、`folder.write(uri, name, text)`：用户通过设置页 `folder` 字段选择的公共目录（SAF tree URI），平铺文件。

宿主侧实现见 `app/.../plugin/RimeHostApiImpl.kt`；沙箱桥接见 `LuaScriptRuntime.buildRimeTable`。

## 设置页新增

- `UiNodeType.FOLDER`（Lua type = `folder`）：设置页用系统目录选择器选文件夹，存 SAF URI。
- `UiNodeType.SELECT_PAIR`（Lua type = `select_pair`）：一行两个下拉。`options` / `optionLabels` 是左栏选项，`secondaryOptions` 是右栏数字选项；值存为 `左侧值:右侧值`。左侧值自身含 `:`（如 `move:end`）或为无参数功能（如 `radical`）时右栏禁用，存原值。
- `IPluginConfigurable.onConfigChanged(key, value)`：`switch` / `select` / `multi_select` / `entries` / `folder` 改完立即回调插件；文本框不逐字回调。
- `host.resource.read(name)`：插件读取自己 `resources/` 下的文本资源。
- `LuaPluginAdapter.getSettingsSchema()` 不再懒缓存，重新打开设置页即可看到插件扫描到的新功能文件。

## 大写键路由

CyIME 原来把中文模式的大写字母（上滑 A、长按 A 等）在 `onCommitText` 里直接当普通文字上屏，根本不进 Rime。现在：

- 插件给某方案设置 `candidate` 时，只有候选栏有候选才把大写键送进 Rime（交给方案里 `cyime_input_enhance.bootstrap` 处理器）；
- `always` 时无论有没有候选都送进 Rime，由处理器决定直出还是重复；
- `off` 时保持原样。

`ImeKeyRouter` 里由 `SettingsPreferences.pluginRimeCapitalsMode` 读取，改动只影响用户选中的方案。

## 数字键路由

同样在 `ImeKeyboardCallbacks.onCommitText` / `onCommitExactText`，以及 `onKeyPress` 里
原本会把字面标点直接上屏的分支：方案设置了
`pluginRimeCommitChars` 且当前有候选时，命中集合的单个字符改为走 `handleKeyPress`，交给
Rime 的处理器链。这样数字行/上滑/长按得到的数字和方括号才能真正触发方案的 `key_binder`
或插件的定位/定字处理器，而不是在 host 侧被 `commitLiteralText` 吃掉。没有候选时保持原样。

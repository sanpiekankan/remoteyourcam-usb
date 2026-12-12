# Android 手机通过 USB 读取 Canon 相机图片评级（Rating）可行性技术研究

## 研究目标

验证以下场景是否可行：

```text
Canon EOS 5D Mark IV
        │
     USB/PTP
        │
 Android手机/平板
        │
读取照片评级（★1~★5）
```

要求：

- 不导入全部 RAW 文件
- 直接访问相机存储
- 获取图片评级（Rating）
- 实现类似 Photo Mechanic、Cascable 的选片体验

---

# 结论

## 可行性评级

| 技术路径 | 可行性 | 风险 |
|-----------|---------|---------|
| PTP直接读取Rating属性 | ⚠️ 不确定 | 高 |
| 下载缩略图解析Rating | ✅ 可行 | 低 |
| 下载嵌入JPEG Preview解析Rating | ✅ 可行 | 低 |
| 下载原图解析Rating | ✅ 可行 | 极低 |
| Canon SDK读取Rating | ✅ 高可行 | 中 |

结论：

> Android 可以实现照片评级读取，但不能依赖 Canon PTP 标准属性直接获取 Rating，必须设计兼容方案。

---

# Canon Rating 存储机制

用户在相机中操作：

```text
PLAY
→ Rating
→ ★★★★★
```

评分信息通常写入：

## 1. EXIF

例如：

```text
Rating = 5
```

---

## 2. XMP

Adobe兼容格式：

```xml
<xmp:Rating>5</xmp:Rating>
```

---

## 3. Canon MakerNote

部分机型：

```text
Canon Rating
```

属于佳能私有 Metadata。

---

# 路径一：PTP直接读取 Rating

## 理论依据

PTP标准定义：

```text
Object Property

0x5001 StorageID
0x5002 ObjectFormat
...
0x5010 DateCreated

0x5011 Rating
```

理论上：

```text
GetObjectPropValue
(Property=Rating)
```

返回：

```text
0~5
```

---

## 实际情况

Canon 并未公开完整支持列表。

实际经验表明：

```text
GetObjectInfo
GetThumb
GetObject
```

基本支持。

而：

```text
GetObjectPropValue(Rating)
```

存在以下情况：

### 情况1

直接返回：

```text
Operation Not Supported
```

---

### 情况2

返回：

```text
Property Not Found
```

---

### 情况3

部分机型支持

但型号差异明显。

---

## 风险评估

| 项目 | 评估 |
|--------|--------|
| 技术复杂度 | 低 |
| 成功率 | 中低 |
| 跨型号兼容性 | 差 |
| 推荐程度 | ★★☆☆☆ |

### 结论

不建议作为主要实现方案。

---

# 路径二：缩略图解析 Rating

## 技术方案

PTP获取：

```text
GetThumb
```

返回：

```text
JPEG Thumbnail
```

通常：

```text
20KB~100KB
```

---

然后解析：

```text
EXIF
XMP
MakerNote
```

获取：

```text
Rating
```

---

## 优势

无需下载RAW。

例如：

```text
1000张照片

缩略图：
50MB左右

RAW：
约30GB
```

性能差异巨大。

---

## 风险

部分相机缩略图可能被重新编码。

可能导致：

```text
Metadata丢失
```

出现：

```text
能看到缩略图

读不到Rating
```

---

## 风险评估

| 项目 | 评估 |
|--------|--------|
| 技术复杂度 | 低 |
| 成功率 | 中 |
| 推荐程度 | ★★★☆☆ |

---

# 路径三：嵌入 JPEG Preview 解析 Rating

## 技术方案

读取 RAW 内部预览图。

例如：

```text
CR2

┌────────────┐
│ RAW DATA   │
├────────────┤
│ PreviewJPG │
└────────────┘
```

---

常见尺寸：

```text
1620×1080
2048×1365
```

大小：

```text
200KB~2MB
```

---

解析：

```text
EXIF

XMP

MakerNote
```

获取：

```text
Rating
```

---

## 优势

保留原始 Metadata 的概率远高于 Thumbnail。

兼顾：

```text
速度

画质

可靠性
```

---

## 风险评估

| 项目 | 评估 |
|--------|--------|
| 技术复杂度 | 中 |
| 成功率 | 高 |
| 推荐程度 | ★★★★★ |

### 结论

最适合商业产品。

---

# 路径四：下载原图解析

## 技术流程

```text
GetObject
```

完整下载：

```text
IMG_1234.CR2
```

之后：

```text
ExifTool

Metadata Extractor

Apache Commons Imaging
```

解析：

```text
Rating
```

---

## 优势

准确率最高。

---

## 问题

假设：

```text
1000张RAW

平均30MB
```

需要：

```text
≈30GB传输
```

现场不可接受。

---

## 风险评估

| 项目 | 评估 |
|--------|--------|
| 准确率 | 极高 |
| 性能 | 极差 |
| 推荐程度 | ★☆☆☆☆ |

### 结论

仅适合作为兜底方案。

---

# 路径五：Canon EDSDK

## 技术方案

通过 Canon 官方 SDK：

```text
EDSDK
↓
Camera
↓
Metadata
↓
Rating
```

读取。

---

## 优势

最接近官方支持。

---

## 问题

Android不属于 Canon 官方主要支持平台。

通常需要：

```text
JNI

NDK

SDK适配
```

开发成本较高。

---

## 风险评估

| 项目 | 评估 |
|--------|--------|
| 准确率 | 高 |
| 开发难度 | 高 |
| 推荐程度 | ★★★☆☆ |

---

# 推荐实施路线

## MVP阶段

第一阶段验证：

```text
USB连接

读取Object List

获取Preview JPEG

解析XMP Rating
```

### 验证机型

```text
Canon EOS 5D Mark IV

Canon EOS R5

Canon EOS R6
```

### 验证指标

```text
Rating是否保留

读取耗时

兼容性
```

---

## 产品化阶段

采用三级降级策略：

```text
Level 1
PTP Rating
        ↓
Level 2
Preview JPEG Metadata
        ↓
Level 3
Original File Metadata
```

自动Fallback。

---

# 建议技术架构

```text
Android App
    │
USB Host API
    │
PTP / MTP
    │
Object Handles
    │
Embedded Preview JPEG
    │
EXIF / XMP Parser
    │
Rating Extractor
    │
Photo Selection UI
```

---

# 推荐技术栈

## Android

```text
Kotlin
Jetpack Compose
```

---

## USB通信

```text
Android USB Host API
```

---

## 相机协议

优先：

```text
libgphoto2
```

备选：

```text
libptp2
```

---

## Metadata解析

### EXIF

```text
androidx.exifinterface
```

### XMP

```text
Adobe XMP Toolkit
```

### Canon私有标签

```text
metadata-extractor
```

---

# 最终结论

对于 Android 选片工具而言：

**不能将 PTP 标准 Rating 属性作为唯一实现方案。**

最佳产品方案应为：

```text
USB OTG
    ↓
PTP获取文件列表
    ↓
获取Embedded Preview JPEG
    ↓
解析EXIF / XMP / Canon MakerNote
    ↓
获取Rating
```

综合评估：

| 指标 | 评级 |
|--------|--------|
| 技术可行性 | ★★★★★ |
| Android实现难度 | ★★★☆☆ |
| Canon兼容性 | ★★★★☆ |
| 商业落地风险 | ★★☆☆☆ |
| MVP可实现性 | ★★★★★ |

## 核心结论

对于 Canon 5D Mark IV、R5、R6 等机型：

> 通过 Android USB OTG + PTP 获取 Embedded Preview JPEG，并解析 EXIF/XMP/Canon MakerNote 中的 Rating 信息，是目前实现专业摄影选片工具最稳妥、兼容性最高、性能最佳的方案。
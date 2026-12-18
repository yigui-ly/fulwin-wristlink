package io.github.cheryvehiclesdk

/** Explicit platform business rejections are distinct from transport/authentication failures. */
class DTSPWakeupException: Exception("DTSP（616）：车辆唤醒失败，请稍后重试。本次未取得控制回执。")
class DTSPParameterException(val serverMessage: String): Exception("DTSP 参数被拒绝（401）："+serverMessage.ifBlank {"请求参数格式不正确"})

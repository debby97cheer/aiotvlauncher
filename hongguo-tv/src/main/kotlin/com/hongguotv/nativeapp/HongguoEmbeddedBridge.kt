package com.hongguotv.nativeapp

/**
 * NextTV 主 Activity 与内嵌「红果」Tab 视图宿主之间的轻量桥接：
 * 仅在用户处于「红果」Tab 时持有当前 [HongguoViewHost]，用于转发遥控器按键、
 * 鼠标滚轮、返回键、权限/SAF 回调与内存回收通知，离开 Tab 时立即清零。
 */
object HongguoEmbeddedBridge {
    @Volatile
    var activeHost: HongguoViewHost? = null
}

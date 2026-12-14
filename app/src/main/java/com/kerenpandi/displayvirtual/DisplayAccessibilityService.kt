package com.kerenpandi.displayvirtual

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent

class DisplayAccessibilityService : AccessibilityService() {
    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() = Unit
}

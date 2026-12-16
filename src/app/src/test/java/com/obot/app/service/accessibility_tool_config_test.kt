package com.obot.app.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class AccessibilityToolConfigTest {
    @Test
    fun `accessibility service declares accessibility tool for data sensitive system dialogs`() {
        val appProjectDir = System.getProperty("obot.app.project.dir")
            ?: error("缺少 Gradle 注入的 obot.app.project.dir，无法定位无障碍配置")
        val configFile = File(appProjectDir, "src/main/res/xml/accessibility_service_config.xml")
        assertTrue("应存在无障碍配置文件：${configFile.absolutePath}", configFile.isFile)
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        }
        val root = factory.newDocumentBuilder().parse(configFile).documentElement
        assertEquals("accessibility-service", root.tagName)
        assertEquals(
            "Android 14+ 权限弹窗等 accessibilityDataSensitive 窗口仅在服务声明 isAccessibilityTool=true 时返回根节点",
            "true",
            root.getAttributeNS("http://schemas.android.com/apk/res/android", "isAccessibilityTool"),
        )
    }
}

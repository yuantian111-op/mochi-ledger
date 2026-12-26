package com.mochi.ledger

import com.mochi.ledger.parser.ZipPasscodeExtractor
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class ZipPasscodeExtractorTest {
    @Test
    fun `从微信支付账单下载通知中提取六位解压码`() {
        assertEquals("830426", ZipPasscodeExtractor.extract("你申请的微信支付账单已生成，解压密码：830426，请于24小时内下载"))
        assertEquals("830426", ZipPasscodeExtractor.extract("【微信支付】账单已发送，解压码 830426"))
        assertEquals("123456", ZipPasscodeExtractor.extract("微信支付账单：解压码:123456"))
        assertEquals("654321", ZipPasscodeExtractor.extract("提取码：654321"))
    }

    @Test
    fun `普通支付通知与验证码短信不会被误提取为解压码`() {
        assertNull(ZipPasscodeExtractor.extract("支付成功 ¥19.90 商户全称：瑞幸咖啡(高新店)"))
        assertNull(ZipPasscodeExtractor.extract("验证码 830426，5分钟内有效"))
        assertNull(ZipPasscodeExtractor.extract("您的账号异常，请登录小程序查看"))
        assertNull(ZipPasscodeExtractor.extract(""))
    }

    @Test
    fun `密码后跟短空格或冒号变体也能匹配`() {
        assertEquals("090807", ZipPasscodeExtractor.extract("账单下载 解压码 ：090807"))
        assertEquals("1234", ZipPasscodeExtractor.extract("解压码为1234"))
    }
}

package com.amiralizaheri.protectorai
import org.junit.Assert.*
import org.junit.Test
import java.io.File
class AppLogTest {
 @Test fun logRedactsSecrets() {
  val file=File.createTempFile("protector-log",".txt"); val log=AppLog(file)
  log.append("ERROR","update","token=ghp_12345678901234567890 Bearer abcdefghijklmnop")
  val text=log.readAll(); assertFalse(text.contains("ghp_")); assertFalse(text.contains("abcdefghijklmnop")); assertTrue(text.contains("[راز حذف شد]"))
 }
 @Test fun trustedGithubHostAllowedButPrivateLiteralRejected() {
  SafeUrl.validateHttps("https://raw.githubusercontent.com/amiralizaheri090-bit/protector-ai/main/update.json", resolveDns=false, trustedPublicHosts=setOf("raw.githubusercontent.com"))
  assertThrows(IllegalArgumentException::class.java) { SafeUrl.validateHttps("https://192.168.1.1/update.json", resolveDns=false, trustedPublicHosts=setOf("raw.githubusercontent.com")) }
 }
}

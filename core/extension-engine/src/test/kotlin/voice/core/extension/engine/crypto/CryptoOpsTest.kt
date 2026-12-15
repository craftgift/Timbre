package voice.core.extension.engine.crypto

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class CryptoOpsTest {

  @Test
  fun md5() {
    assertEquals("900150983cd24fb0d6963f7d28e17f72", CryptoOps.md5Hex("abc"))
    assertEquals("d41d8cd98f00b204e9800998ecf8427e", CryptoOps.md5Hex(""))
  }

  @Test
  fun sha256() {
    assertEquals(
      "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
      CryptoOps.sha256Hex("abc"),
    )
  }

  @Test
  fun aesEcbFips197Vector() {
    // FIPS-197 appendix C.1 (no padding path checked through the raw block):
    // PKCS#7 adds a full block for an exact 16-byte input, so encrypt 16 bytes
    // and expect the FIPS block followed by an encrypted padding block.
    val key = "000102030405060708090a0b0c0d0e0f".hexToByteArray()
    val plaintext = "00112233445566778899aabbccddeeff".hexToByteArray()
    val out = CryptoOps.aesEcbEncrypt(plaintext, key)
    assertEquals(32, out.size)
    assertEquals("69c4e0d86a7b0430d8cdb78070b4c55a", out.copyOfRange(0, 16).toHexString())
    assertContentEquals(plaintext, CryptoOps.aesEcbDecrypt(out, key))
  }

  @Test
  fun aesEcbUtf8KeyLikeSourceScripts() {
    // mirrors the itingshu audio request: 16-char ascii key, utf8 payload
    val key = "ag5fmPpUrWwDAMY6".toByteArray(Charsets.UTF_8)
    val plaintext = "2.6.5-1699999999-0123456789abcdef0123456789abcdef"
    val encrypted = CryptoOps.aesEcbEncrypt(plaintext.toByteArray(Charsets.UTF_8), key)
    assertContentEquals(plaintext.toByteArray(Charsets.UTF_8), CryptoOps.aesEcbDecrypt(encrypted, key))
  }

  @Test
  fun aesGcmVector() {
    // NIST GCM test case: known key/iv/plaintext, ct||tag must decrypt back
    val key = "feffe9928665731c6d6a8f9467308308".hexToByteArray()
    val nonce = "cafebabefacedbaddecaf888".hexToByteArray()
    val plaintext =
      (
        "d9313225f88406e5a55909c5aff5269a86a7a9531534f7da2e4c303d8a318a72" +
          "1c3c0c95956809532fcf0e2449a6b525b16aedf5aa0de657ba637b39"
        )
        .hexToByteArray()
    val out = CryptoOps.aesGcmEncrypt(key, nonce, plaintext, null)
    assertEquals(plaintext.size + 16, out.size)
    assertContentEquals(plaintext, CryptoOps.aesGcmDecrypt(key, nonce, out, null))
  }

  @Test
  fun aesGcmDetectsTampering() {
    val key = ByteArray(16) { it.toByte() }
    val nonce = ByteArray(12) { (it + 1).toByte() }
    val out = CryptoOps.aesGcmEncrypt(key, nonce, "payload".toByteArray(), null)
    out[0] = (out[0].toInt() xor 1).toByte()
    assertFailsWith<Exception> { CryptoOps.aesGcmDecrypt(key, nonce, out, null) }
  }

  @Test
  fun urlEncodeDecode() {
    assertEquals("%E6%96%97%E7%BD%97", CryptoOps.urlEncode("斗罗"))
    assertEquals("a%20b", CryptoOps.urlEncode("a b"))
    assertEquals("斗罗", CryptoOps.urlDecode(CryptoOps.urlEncode("斗罗")))
  }

  @Test
  fun aesCbcRoundTrips() {
    val key = "1234567890123456".toByteArray(Charsets.UTF_8)
    val iv = "abcdefghijklmnop".toByteArray(Charsets.UTF_8)
    val plaintext = "斗罗大陆 第 1 集".toByteArray(Charsets.UTF_8)

    val cipher = CryptoOps.aesCbcEncrypt(plaintext, key, iv)

    assertEquals(0, cipher.size % 16, "CBC 输出必须是块大小的整数倍")
    assertContentEquals(plaintext, CryptoOps.aesCbcDecrypt(cipher, key, iv))
  }

  /**
   * NetEase's weapi = CBC(text, presetKey, iv) → base64 → CBC(that, randomKey, iv)
   * → base64. This pins the shape the server accepts: the second pass must
   * accept an ASCII base64 body and still decode back to the first ciphertext.
   */
  @Test
  fun aesCbcChainsTheWayWeapiDoes() {
    val presetKey = "0CoJUm6Qyw8W8jud".toByteArray(Charsets.UTF_8)
    val randomKey = "abcdefghijklmnop".toByteArray(Charsets.UTF_8)
    val iv = "0102030405060708".toByteArray(Charsets.UTF_8)
    val payload = """{"id":"1234","csrf_token":""}""".toByteArray(Charsets.UTF_8)

    val first = CryptoOps.aesCbcEncrypt(payload, presetKey, iv).toBase64()
    val second = CryptoOps.aesCbcEncrypt(first.toByteArray(Charsets.UTF_8), randomKey, iv)

    val unwrapped = CryptoOps.aesCbcDecrypt(second, randomKey, iv).toString(Charsets.UTF_8)
    assertEquals(first, unwrapped)
    assertContentEquals(
      payload,
      CryptoOps.aesCbcDecrypt(unwrapped.fromBase64(), presetKey, iv),
    )
  }

  @Test
  fun rsaProducesModulusSizedBlock() {
    // NetEase's public modulus (1024 bit), verbatim as their web client ships it.
    val modulus =
      "00e0b509f6259df8642dbc35662901477df22677ec152b5ff68ace615bb7b7" +
        "25152b3ab17a876aea8a5aa76d2e417629ec4ee341f56135fccf695280104e" +
        "0312ecbda92557c93870114af6c9d05c4f7f0c3685b7a46bee255932575cce" +
        "10b424d813cfe4875d3e82047b97ddef52741d546b8e289dc6935b3ece0462" +
        "db0a22b8e7"
    val block = CryptoOps.rsaEncryptNoPadding(ByteArray(16) { 0x11 }, modulus, "010001")

    assertEquals(128, block.size, "1024 位模数应输出 128 字节")
    // Deterministic for the same input: no random padding by design.
    assertContentEquals(block, CryptoOps.rsaEncryptNoPadding(ByteArray(16) { 0x11 }, modulus, "010001"))
  }

  @Test
  fun rsaRejectsOversizedInput() {
    val modulus = "00" + "ff".repeat(127) // 1024 bit
    assertFailsWith<IllegalArgumentException> {
      CryptoOps.rsaEncryptNoPadding(ByteArray(200) { 1 }, modulus, "010001")
    }
  }

  private fun ByteArray.toBase64(): String = java.util.Base64.getEncoder().encodeToString(this)

  private fun String.fromBase64(): ByteArray = java.util.Base64.getDecoder().decode(this)
}

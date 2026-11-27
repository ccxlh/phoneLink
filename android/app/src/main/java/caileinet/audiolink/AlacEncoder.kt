package caileinet.audiolink

/**
 * 最小 ALAC 编码器：只生成「未压缩（escape）」帧。
 * AirPlay 2 接收端按 audioFormat=ALAC/44100/16/2、spf=352 解码，
 * 未压缩帧是 ALAC 标准的一部分，任何合规解码器都必须支持，
 * 从而避免在 Android 上实现完整的自适应预测 + Rice 编码。
 *
 * 帧头 23 位（大端位序）：
 *   3 位 声道数-1（立体声=1）
 *   4 位 0
 *  12 位 0
 *   1 位 hassize=0（帧长取配置值 352）
 *   2 位 uncompressed_bytes=0
 *   1 位 isnotcompressed=1
 * 随后每帧 16 位左声道 + 16 位右声道（有符号，大端位序）。
 */
object AlacEncoder {

    fun encodeStereo16(pcmLittleEndian: ByteArray, frames: Int): ByteArray {
        val totalBits = 23 + frames * 32
        val out = ByteArray((totalBits + 7) / 8)
        var bitPos = 0

        fun writeBits(value: Int, count: Int) {
            var i = count - 1
            while (i >= 0) {
                if ((value ushr i) and 1 != 0) {
                    val idx = bitPos ushr 3
                    out[idx] = (out[idx].toInt() or (0x80 ushr (bitPos and 7))).toByte()
                }
                bitPos++
                i--
            }
        }

        writeBits(1, 3)
        writeBits(0, 4)
        writeBits(0, 12)
        writeBits(0, 1)
        writeBits(0, 2)
        writeBits(1, 1)

        var i = 0
        var f = 0
        while (f < frames) {
            val l = (pcmLittleEndian[i].toInt() and 0xFF) or (pcmLittleEndian[i + 1].toInt() shl 8)
            val r = (pcmLittleEndian[i + 2].toInt() and 0xFF) or (pcmLittleEndian[i + 3].toInt() shl 8)
            writeBits(l and 0xFFFF, 16)
            writeBits(r and 0xFFFF, 16)
            i += 4
            f++
        }
        return out
    }
}
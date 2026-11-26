package caileinet.audiolink

/**
 * 音频传输公共接口：PC 私有协议（UdpSender）、DLNA、AirPlay 共用同一条采集管线。
 * start 内部自行起线程；连接成功/失败通过构造时传入的回调通知 CaptureService。
 */
interface AudioTransport {
    fun start()

    /** 采集线程调用：只入队，不阻塞 */
    fun sendAudio(pcm: ByteArray, length: Int)

    fun stop()
}
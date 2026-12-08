package io.livebridge.dlna;

/**
 * DIDL-Lite 元数据构造器。
 *
 * <p>DLNA 推送时除了给一个 URL，还要告诉设备"这是什么内容"——即 DIDL-Lite 文档。
 * 设备靠 {@code protocolInfo} 判断自己能不能播：格式写错（比如把 HLS 写成 video/mp4），
 * 表现就是"投屏成功但黑屏"。
 */
public final class DidlLite {

    private DidlLite() {
    }

    /**
     * 构造一个视频 item。
     *
     * @param title    显示名称（一般用房间名）
     * @param url      媒体地址
     * @param mimeType 媒体类型，如 {@code application/vnd.apple.mpegurl}、{@code video/x-flv}
     */
    public static String videoItem(String title, String url, String mimeType) {
        return "<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\""
                + " xmlns:dc=\"http://purl.org/dc/elements/1.1/\""
                + " xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\">"
                + "<item id=\"0\" parentID=\"-1\" restricted=\"1\">"
                + "<dc:title>" + XmlText.escape(title) + "</dc:title>"
                + "<upnp:class>object.item.videoItem</upnp:class>"
                + "<res protocolInfo=\"http-get:*:" + XmlText.escape(mimeType) + ":*\">"
                + XmlText.escape(url)
                + "</res>"
                + "</item>"
                + "</DIDL-Lite>";
    }
}

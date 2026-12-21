use crate::dlna::xml::escape_xml;

/// DIDL-Lite 元数据构造器：告诉设备"这是什么内容"。
pub fn video_item(title: &str, url: &str, mime_type: &str) -> String {
    format!(
        "<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\"\
         xmlns:dc=\"http://purl.org/dc/elements/1.1/\"\
         xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\">\
         <item id=\"0\" parentID=\"-1\" restricted=\"1\">\
         <dc:title>{}</dc:title>\
         <upnp:class>object.item.videoItem</upnp:class>\
         <res protocolInfo=\"http-get:*:{}:*\">{}</res>\
         </item>\
         </DIDL-Lite>",
        escape_xml(title),
        escape_xml(mime_type),
        escape_xml(url)
    )
}

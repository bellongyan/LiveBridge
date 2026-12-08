package io.livebridge.dlna;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.StringReader;
import java.net.URI;
import java.util.Optional;

/**
 * UPnP 设备描述（Device Description）的解析结果。
 *
 * <p>SSDP 只告诉我们"有这么个设备 + 描述 XML 在哪"，真正的设备名、类型、
 * AVTransport 控制地址都要从这份 XML 里取：
 *
 * <pre>
 * &lt;root&gt;
 *   &lt;device&gt;
 *     &lt;deviceType&gt;urn:schemas-upnp-org:device:MediaRenderer:1&lt;/deviceType&gt;
 *     &lt;friendlyName&gt;客厅电视&lt;/friendlyName&gt;
 *     &lt;UDN&gt;uuid:xxxx&lt;/UDN&gt;
 *     &lt;serviceList&gt;
 *       &lt;service&gt;
 *         &lt;serviceType&gt;urn:schemas-upnp-org:service:AVTransport:1&lt;/serviceType&gt;
 *         &lt;controlURL&gt;/upnp/control/AVTransport1&lt;/controlURL&gt;
 *       &lt;/service&gt;
 *     &lt;/serviceList&gt;
 *   &lt;/device&gt;
 * &lt;/root&gt;
 * </pre>
 *
 * @param udn          设备唯一标识（uuid:...）
 * @param friendlyName 设备显示名
 * @param modelName    型号
 * @param manufacturer 厂商
 * @param deviceType   设备类型
 * @param controlUrl   AVTransport 控制地址（已按描述 URL 解析为绝对地址）
 */
public record DeviceDescription(
        String udn,
        String friendlyName,
        String modelName,
        String manufacturer,
        String deviceType,
        URI controlUrl) {

    public static final String MEDIA_RENDERER = "urn:schemas-upnp-org:device:MediaRenderer";
    public static final String AV_TRANSPORT = "urn:schemas-upnp-org:service:AVTransport";

    public boolean isMediaRenderer() {
        return deviceType != null && deviceType.startsWith(MEDIA_RENDERER);
    }

    /**
     * 解析设备描述 XML。找不到 MediaRenderer 设备或缺少 AVTransport 控制地址时返回 {@link Optional#empty()}。
     *
     * @param xml      描述 XML
     * @param location 描述 XML 的 URL（用于把相对 controlURL 解析成绝对地址）
     */
    public static Optional<DeviceDescription> parse(String xml, URI location) {
        try {
            Document document = newBuilder().parse(new InputSource(new StringReader(xml)));
            NodeList devices = document.getElementsByTagName("device");
            for (int i = 0; i < devices.getLength(); i++) {
                Element device = (Element) devices.item(i);
                String type = childText(device, "deviceType");
                if (type == null || !type.startsWith(MEDIA_RENDERER)) {
                    // 嵌套在 MediaServer 里的渲染器也会被遍历到，这里只跳过非渲染器节点
                    continue;
                }
                URI controlUrl = findAvTransportControlUrl(device, location);
                if (controlUrl == null) {
                    continue;
                }
                String udn = childText(device, "UDN");
                if (udn == null || udn.isBlank()) {
                    continue;
                }
                return Optional.of(new DeviceDescription(
                        udn.trim(),
                        fallback(childText(device, "friendlyName"), udn.trim()),
                        fallback(childText(device, "modelName"), "-"),
                        fallback(childText(device, "manufacturer"), "-"),
                        type.trim(),
                        controlUrl));
            }
            return Optional.empty();
        } catch (Exception ex) {
            return Optional.empty();
        }
    }

    private static DocumentBuilder newBuilder() throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        // 设备描述来自网络，必须禁用 DTD / 外部实体，避免 XXE
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
        factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
        factory.setExpandEntityReferences(false);
        return factory.newDocumentBuilder();
    }

    /** 在 device 的 serviceList 里找 AVTransport 服务，并解析其 controlURL。 */
    private static URI findAvTransportControlUrl(Element device, URI location) {
        for (Element service : childElements(device, "serviceList", "service")) {
            String serviceType = childText(service, "serviceType");
            String controlUrl = childText(service, "controlURL");
            if (serviceType != null && serviceType.startsWith(AV_TRANSPORT)
                    && controlUrl != null && !controlUrl.isBlank()) {
                try {
                    URI resolved = location.resolve(controlUrl.trim());
                    return resolved.isAbsolute() ? resolved : null;
                } catch (IllegalArgumentException ex) {
                    return null;
                }
            }
        }
        return null;
    }

    /** 取 parent 下 listTag/listItemTag 层级的所有子元素（只下钻两层，避免误取嵌套设备）。 */
    private static Iterable<Element> childElements(Element parent, String listTag, String listItemTag) {
        java.util.List<Element> result = new java.util.ArrayList<>();
        for (Node node = parent.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (node.getNodeType() != Node.ELEMENT_NODE || !listTag.equals(((Element) node).getTagName())) {
                continue;
            }
            for (Node child = node.getFirstChild(); child != null; child = child.getNextSibling()) {
                if (child.getNodeType() == Node.ELEMENT_NODE && listItemTag.equals(((Element) child).getTagName())) {
                    result.add((Element) child);
                }
            }
        }
        return result;
    }

    private static String childText(Element parent, String tagName) {
        for (Node node = parent.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (node.getNodeType() == Node.ELEMENT_NODE && tagName.equals(((Element) node).getTagName())) {
                String text = node.getTextContent();
                return text == null ? null : text.trim();
            }
        }
        return null;
    }

    private static String fallback(String value, String defaultValue) {
        return value == null || value.isBlank() ? defaultValue : value;
    }
}

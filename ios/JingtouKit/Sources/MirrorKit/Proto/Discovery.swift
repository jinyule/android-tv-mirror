import Foundation

/// UDP 发现报文。请求：MIRROR_DISCOVER\nproto=1\n；应答：MIRROR_HERE\nproto=1\nname=…\nport=…\n[tvId=…\n][pairQr=1\n]
enum Discovery {
    static let requestTag = "MIRROR_DISCOVER"
    static let responseTag = "MIRROR_HERE"

    static func buildRequest() -> Data {
        var kv = KeyValues()
        kv.put("proto", Proto.version)
        return Data((requestTag + "\n").utf8) + kv.encode()
    }

    static func isRequest(_ data: Data) -> Bool {
        let line = data.prefix { $0 != 0x0A }
        return String(decoding: line, as: UTF8.self).javaTrimmed == requestTag
    }

    /// 不是应答时返回 nil。
    static func parseResponse(_ data: Data) -> KeyValues? {
        guard let nl = data.firstIndex(of: 0x0A),
              String(decoding: data[data.startIndex..<nl], as: UTF8.self).javaTrimmed == responseTag else { return nil }
        return KeyValues.decode(Data(data[data.index(after: nl)...]))
    }

    /// 假电视（单测）用。
    static func buildResponse(name: String, port: Int, tvId: String? = nil, pairQr: Bool = false) -> Data {
        var kv = KeyValues()
        kv.put("proto", Proto.version)
        kv.put("name", name)
        kv.put("port", port)
        if let id = tvId, ProtocolFields.isValidTvId(id) { kv.put(Proto.keyTvId, id) }
        if pairQr { kv.put(Proto.keyPairQr, Proto.pairQrVersion) }
        return Data((responseTag + "\n").utf8) + kv.encode()
    }
}

/// 电视给人看的名字：「电视名-短号」。短号是 tvId 去掉连字符后的前 4 位大写，电视上写的也是它。只用来显示，不当身份用。
public enum TvLabel {
    static let codeChars = 4

    public static func code(_ tvId: String?) -> String {
        guard let id = tvId, ProtocolFields.isValidTvId(id) else { return "" }
        let s = id.replacingOccurrences(of: "-", with: "")
        return s.count < codeChars ? "" : s.prefix(codeChars).uppercased()
    }

    public static func full(_ name: String?, _ tvId: String?) -> String {
        let n = (name ?? "").javaTrimmed
        let c = code(tvId)
        if c.isEmpty { return n }
        return n.isEmpty ? c : n + "-" + c
    }
}

/// 手机让电视在画面上写一段说明（TV_TIP）。只传约定的代号，字由电视自己写。
enum TvTip {
    static let key = "tip"
    static let black = "black"
    static let none = "none"
    /// HELLO_ACK：电视认得 TV_TIP。
    static let keySupport = "tvTip"
    static let maxBytes = 256
    /// 要一直写着，至少隔这么久重发一次。
    static let repeatMs: Int64 = 2_000
    /// 电视这么久没再收到就自己收起。
    static let expireMs: Int64 = 6_000

    static func supported(_ ack: KeyValues?) -> Bool { (ack?.getLong(keySupport, 0) ?? 0) >= 1 }

    static func message(_ code: String) -> Message {
        var kv = KeyValues()
        kv.put(key, code)
        return Message(type: MsgType.tvTip, kv: kv)
    }

    /// 除了认得的代号，其余一律当成收起。
    static func code(_ m: Message?) -> String {
        guard let m = m, m.type == MsgType.tvTip, m.payload.count <= maxBytes else { return none }
        return m.kv.get(key) == black ? black : none
    }
}

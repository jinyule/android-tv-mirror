// 用 macOS Vision（VNDetectBarcodesRequest）解码图片里的二维码，把内容逐行打到标准输出。
// 用法：swift tools/testsender/qr-decode.swift <图片路径>
// 用来核对电视端编码器（Nayuki）的输出、电视截图上的二维码（DESIGN-qr-pairing §9）。
// 注意：内容里有配对密码，只在本机核对，不要把输出贴到别处。
import Foundation
import Vision
import CoreImage

guard CommandLine.arguments.count >= 2 else {
    FileHandle.standardError.write("用法: swift qr-decode.swift <图片>\n".data(using: .utf8)!)
    exit(2)
}
let url = URL(fileURLWithPath: CommandLine.arguments[1])
guard let image = CIImage(contentsOf: url) else {
    FileHandle.standardError.write("读不了图片\n".data(using: .utf8)!)
    exit(1)
}
let request = VNDetectBarcodesRequest()
request.symbologies = [.qr]
let handler = VNImageRequestHandler(ciImage: image, options: [:])
do {
    try handler.perform([request])
} catch {
    FileHandle.standardError.write("解码失败：\(error)\n".data(using: .utf8)!)
    exit(1)
}
let results = request.results ?? []
if results.isEmpty {
    FileHandle.standardError.write("没找到二维码\n".data(using: .utf8)!)
    exit(1)
}
for r in results {
    print(r.payloadStringValue ?? "")
}

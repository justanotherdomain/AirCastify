// Draws the app icon: a play-shaped sail riding the wind. Usage: swift icon.swift <output.iconset>
import AppKit

let folder = URL(fileURLWithPath: CommandLine.arguments[1])
try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
let rgb = CGColorSpace(name: CGColorSpace.sRGB)!
func color(_ hex: Int, _ alpha: CGFloat = 1) -> CGColor {
    CGColor(colorSpace: rgb, components: [CGFloat(hex >> 16) / 255, CGFloat(hex >> 8 & 255) / 255, CGFloat(hex & 255) / 255, alpha])!
}
func gradient(_ colors: CGColor...) -> CGGradient { CGGradient(colorsSpace: rgb, colors: colors as CFArray, locations: nil)! }

func draw(_ c: CGContext) {  // 1024 x 1024, origin at the bottom left
    let tile = CGPath(roundedRect: CGRect(x: 100, y: 100, width: 824, height: 824), cornerWidth: 186, cornerHeight: 186, transform: nil)
    c.saveGState()
    c.setShadow(offset: CGSize(width: 0, height: -12), blur: 28, color: color(0x000000, 0.35))
    c.addPath(tile); c.setFillColor(color(0x0B3B52)); c.fillPath()
    c.restoreGState()
    c.saveGState()
    c.addPath(tile); c.clip()
    c.drawLinearGradient(gradient(color(0x1FB8AE), color(0x0C5A74), color(0x0A2540)), start: CGPoint(x: 220, y: 924), end: CGPoint(x: 800, y: 100), options: [])
    c.drawRadialGradient(gradient(color(0xBFFFF0, 0.45), color(0xBFFFF0, 0)), startCenter: CGPoint(x: 300, y: 860), startRadius: 0, endCenter: CGPoint(x: 300, y: 860), endRadius: 520, options: [])

    // Wind
    c.setLineCap(.round)
    for (y, width, alpha) in [(392.0, 40.0, 0.95), (308.0, 32.0, 0.6), (232.0, 24.0, 0.32)] {
        let line = CGMutablePath()
        line.move(to: CGPoint(x: 230, y: y - 20))
        line.addCurve(to: CGPoint(x: 800, y: y + 40), control1: CGPoint(x: 420, y: y + 90), control2: CGPoint(x: 590, y: y - 100))
        c.addPath(line); c.setLineWidth(width); c.setStrokeColor(color(0xE9FFFA, alpha)); c.strokePath()
    }

    // Sail: a rounded play triangle, tilted as if catching the wind
    c.translateBy(x: 500, y: 600); c.rotate(by: 0.16)
    let sail = CGMutablePath()
    let corners = [CGPoint(x: -165, y: 215), CGPoint(x: 250, y: 0), CGPoint(x: -165, y: -170)]
    sail.move(to: CGPoint(x: -165, y: 20))
    for i in 0..<3 { sail.addArc(tangent1End: corners[i], tangent2End: corners[(i + 1) % 3], radius: 46) }
    sail.closeSubpath()
    c.saveGState()
    c.setShadow(offset: CGSize(width: 0, height: -18), blur: 40, color: color(0x04172B, 0.55))
    c.addPath(sail); c.setFillColor(color(0xFF8A4C)); c.fillPath()
    c.restoreGState()
    c.addPath(sail); c.clip()
    c.drawLinearGradient(gradient(color(0xFFE08A), color(0xFF9A56), color(0xF4576B)), start: CGPoint(x: -120, y: 200), end: CGPoint(x: 120, y: -170), options: [])
    // Fold that gives the sail depth
    let fold = CGMutablePath()
    fold.move(to: CGPoint(x: -200, y: -200)); fold.addLine(to: CGPoint(x: 280, y: 0)); fold.addQuadCurve(to: CGPoint(x: -200, y: 20), control: CGPoint(x: 20, y: -30)); fold.closeSubpath()
    c.addPath(fold); c.setFillColor(color(0xB8264F, 0.28)); c.fillPath()
    c.restoreGState()
}

for points in [16, 32, 128, 256, 512] {
    for scale in [1, 2] {
        let pixels = points * scale
        let context = CGContext(data: nil, width: pixels, height: pixels, bitsPerComponent: 8, bytesPerRow: 0, space: rgb, bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue)!
        context.scaleBy(x: CGFloat(pixels) / 1024, y: CGFloat(pixels) / 1024)
        draw(context)
        let png = NSBitmapImageRep(cgImage: context.makeImage()!).representation(using: .png, properties: [:])!
        try png.write(to: folder.appendingPathComponent("icon_\(points)x\(points)\(scale == 2 ? "@2x" : "").png"))
    }
}

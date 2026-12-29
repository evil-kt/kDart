import 'dart:math' as math;

import 'package:flutter/widgets.dart';

/// The illustration is the only application-specific Dart widget.
Widget seascape(bool night, double progress) =>
    CustomPaint(painter: _Coast(night, progress));

class _Coast extends CustomPainter {
  const _Coast(this.night, this.progress);
  final bool night;
  final double progress;

  @override
  void paint(Canvas canvas, Size size) {
    final w = size.width, h = size.height;
    final paint = Paint();
    Color tone(int day, int dark) => Color(night ? dark : day);
    void fill(Path path, Color color) {
      canvas.drawPath(path, paint..color = color);
    }

    void box(double x, double y, double width, double height, Color color) {
      canvas.drawRect(Rect.fromLTWH(x, y, width, height), paint..color = color);
    }

    void line(
      double x,
      double y,
      double ex,
      double ey,
      double weight,
      Color color,
    ) {
      canvas.drawLine(
        Offset(x, y),
        Offset(ex, ey),
        paint
          ..strokeWidth = weight
          ..color = color
          ..strokeCap = StrokeCap.round,
      );
    }

    final sky = Offset.zero & size;
    paint.shader = LinearGradient(
      begin: Alignment.topCenter,
      end: const Alignment(0, .35),
      colors: [tone(0xffe5e9d9, 0xff1d3944), tone(0xffffe6bf, 0xff526b80)],
    ).createShader(sky);
    canvas.drawRect(sky, paint);
    paint.shader = null;
    final random = math.Random(12);
    final light = tone(0xfffff9e2, 0xffffebbd);
    final ink = tone(0xff123b44, 0xff081d2b);
    final red = tone(0xffdf573f, 0xffba5947);
    if (night) {
      for (var i = 0; i < 46; i++) {
        canvas.drawCircle(
          Offset(
            w * (.48 + random.nextDouble() * .5),
            h * random.nextDouble() * .51,
          ),
          .45 + random.nextDouble() * .7,
          paint..color = const Color(0x90ffefce),
        );
      }
    }
    final sun = Offset(.68 * w, h * (.32 - progress * .14));
    canvas.drawCircle(sun, 30, paint..color = tone(0xfff18255, 0xffffedc1));
    if (night) {
      final beam = Path()
        ..moveTo(.835 * w, 88)
        ..lineTo(.38 * w, 65)
        ..lineTo(.38 * w, 114)
        ..close();
      fill(beam, const Color(0x30ffefb0));
    } else {
      for (var i = 0; i < 7; i++) {
        final x = w * (.43 + random.nextDouble() * .48);
        final y = 67 + random.nextDouble() * 47;
        line(
          x,
          y,
          x + 28 * random.nextDouble(),
          y,
          1.4,
          const Color(0x9ffff7da),
        );
      }
    }
    for (final bird in [
      Offset(w * .47, 88),
      Offset(w * .54, 70),
      Offset(w * .55, 97),
    ]) {
      final x = bird.dx, y = bird.dy;
      fill(
        Path()
          ..moveTo(x - 7, y - 3)
          ..quadraticBezierTo(x - 2, y - 3, x, y)
          ..quadraticBezierTo(x + 4, y - 4, x + 8, y - 3)
          ..quadraticBezierTo(x + 3, y - 2, x, y + 2)
          ..close(),
        night ? light : ink,
      );
    }

    // Layered headlands and moving highlights on the water.
    fill(
      Path()
        ..moveTo(0, h * .51)
        ..cubicTo(w * .19, h * .49, w * .27, h * .67, w * .56, h * .58)
        ..quadraticBezierTo(w * .8, h * .49, w, h * .4)
        ..lineTo(w, h)
        ..lineTo(0, h)
        ..close(),
      tone(0xff96b9ac, 0xff405d6e),
    );
    box(0, h * .595, w, h * .405, tone(0xff509c9a, 0xff255068));
    fill(
      Path()
        ..moveTo(0, h * .72)
        ..cubicTo(w * .4, h * .65, w * .63, h * .85, w, h * .58)
        ..lineTo(w, h)
        ..lineTo(0, h)
        ..close(),
      tone(0xff227780, 0xff183849),
    );
    for (var i = 0; i < 65; i++) {
      final x = random.nextDouble() * w,
          y = h * (.61 + random.nextDouble() * .38);
      line(
        x,
        y,
        x + 4 + random.nextDouble() * 24,
        y,
        1,
        (x - sun.dx).abs() < 24
            ? const Color(0x99fff0b6)
            : const Color(0x46cdf7dd),
      );
    }

    canvas.save();
    canvas.translate(w * .837, h * .615);
    fill(
      Path()
        ..moveTo(-47, 9)
        ..lineTo(-18, -7)
        ..lineTo(24, -12)
        ..lineTo(w * .2, -39)
        ..lineTo(w * .2, 13)
        ..close(),
      tone(0xff396358, 0xff122e39),
    );
    fill(
      Path()
        ..moveTo(-137, 39)
        ..lineTo(-81, 27)
        ..lineTo(-51, 7)
        ..lineTo(-19, 1)
        ..lineTo(13, 0)
        ..lineTo(44, -13)
        ..lineTo(w * .2, -11)
        ..lineTo(w * .2, h)
        ..lineTo(-55, h)
        ..close(),
      ink,
    );
    final tower = Path()
      ..moveTo(-8, -52)
      ..lineTo(8, -52)
      ..lineTo(14, 0)
      ..lineTo(-14, 0)
      ..close();
    fill(tower, light);
    canvas.save();
    canvas.clipPath(tower);
    box(-16, -37, 32, 10, red);
    box(-16, -15, 32, 10, red);
    fill(
      Path()
        ..moveTo(2, -55)
        ..lineTo(9, 0)
        ..lineTo(18, 0)
        ..lineTo(18, -55)
        ..close(),
      const Color(0x44253a45),
    );
    canvas.restore();
    box(-12, -54, 24, 3, ink);
    box(-7, -65, 14, 11, ink);
    box(-5, -63, 10, 7, night ? const Color(0xffffcb48) : light);
    fill(
      Path()
        ..moveTo(-10, -65)
        ..lineTo(0, -73)
        ..lineTo(10, -65)
        ..close(),
      red,
    );
    line(0, -72, 0, -79, 1.4, ink);
    box(-2, -46, 4, 6, ink);
    box(-2, -24, 4, 6, ink);
    box(-4, -7, 8, 7, ink);
    canvas.restore();

    canvas.save();
    canvas.translate(w * (.16 + .34 * progress), h * .795);
    fill(
      Path()
        ..moveTo(-18, 0)
        ..lineTo(17, 0)
        ..lineTo(11, 6)
        ..lineTo(-11, 6)
        ..close(),
      ink,
    );
    fill(
      Path()
        ..moveTo(-14, -3)
        ..lineTo(0, -36)
        ..lineTo(0, -3)
        ..close(),
      light,
    );
    fill(
      Path()
        ..moveTo(3, -30)
        ..lineTo(16, -3)
        ..lineTo(3, -3)
        ..close(),
      tone(0xffffbb73, 0xfff28a60),
    );
    line(-31, 8, 8, 8, 1, const Color(0xaafff5da));
    canvas.restore();

    fill(
      Path()
        ..moveTo(0, h * .83)
        ..quadraticBezierTo(w * .17, h * .94, w * .37, h)
        ..lineTo(0, h)
        ..close(),
      tone(0xff144d4d, 0xff102534),
    );
    fill(
      Path()
        ..moveTo(w * .42, h)
        ..quadraticBezierTo(w * .6, h * .87, w * .82, h * .85)
        ..lineTo(w, h * .78)
        ..lineTo(w, h)
        ..close(),
      tone(0xff1a524d, 0xff102b34),
    );
    for (var i = 0; i < 1300; i++) {
      canvas.drawCircle(
        Offset(random.nextDouble() * w, random.nextDouble() * h),
        .6,
        paint..color = const Color(0x18ffffff),
      );
    }
  }

  @override
  bool shouldRepaint(_Coast oldDelegate) =>
      night != oldDelegate.night || progress != oldDelegate.progress;
}

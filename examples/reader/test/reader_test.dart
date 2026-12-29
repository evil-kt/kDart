import 'dart:io';
import 'dart:ui' as ui;

import 'package:material_ui/material_ui.dart';
import 'package:flutter/rendering.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';

import 'package:kflutter_reader/kotlin.g.dart' as kt;

const frame = ValueKey('capture');

Future<void> pumpReader(WidgetTester tester, Size size) async {
  tester.view.devicePixelRatio = 1;
  tester.view.physicalSize = size;
  addTearDown(tester.view.resetDevicePixelRatio);
  addTearDown(tester.view.resetPhysicalSize);
  await tester.pumpWidget(RepaintBoundary(key: frame, child: kt.App()));
  await tester.pumpAndSettle();
  expect(tester.takeException(), isNull);
}

Future<void> capture(WidgetTester tester, String name) async {
  final boundary = tester.renderObject<RenderRepaintBoundary>(
    find.byKey(frame),
  );
  await tester.runAsync(() async {
    final image = await boundary.toImage(pixelRatio: 2);
    final data = await image.toByteData(format: ui.ImageByteFormat.png);
    image.dispose();
    final file = File('preview/$name.png');
    await file.parent.create(recursive: true);
    await file.writeAsBytes(data!.buffer.asUint8List());
  });
}

Future<void> press(WidgetTester tester, String text) async {
  await tester.ensureVisible(find.text(text));
  await tester.tap(find.text(text));
  await tester.pumpAndSettle();
  expect(tester.takeException(), isNull);
}

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  setUpAll(() async {
    await (FontLoader(
      'ShelfSans',
    )..addFont(rootBundle.load('fonts/ShelfSans.ttf'))).load();
    await (FontLoader(
      'MaterialIcons',
    )..addFont(rootBundle.load('fonts/MaterialIcons-Regular.otf'))).load();
  });

  testWidgets(
    'Kotlin builds the tree, receives taps and retains nested state',
    (tester) async {
      await pumpReader(tester, const Size(414, 810));
      expect(find.text('海风来信'), findsOneWidget);
      expect(find.text('120'), findsOneWidget);
      expect(find.text('60%'), findsOneWidget);
      expect(
        tester
            .widget<LinearProgressIndicator>(
              find.byType(LinearProgressIndicator),
            )
            .value,
        closeTo(.6, .001),
      );
      await capture(tester, 'day');
      await press(tester, '再读 10 页');
      expect(find.text('130'), findsOneWidget);
      expect(find.text('65%'), findsOneWidget);
      await tester.tap(find.byTooltip('切换夜间'));
      await tester.pumpAndSettle();
      expect(find.byTooltip('切换日间'), findsOneWidget);
      expect(find.text('130'), findsOneWidget);
      await capture(tester, 'night');
      await press(tester, '10 页');
      expect(find.text('120'), findsOneWidget);
      for (var i = 0; i < 8; i++) {
        await press(tester, '再读 10 页');
      }
      expect(find.text('100%'), findsOneWidget);
      expect(find.text('已读完'), findsOneWidget);
      await press(tester, '重新阅读');
      expect(find.text('0%'), findsOneWidget);
      final back = find.ancestor(
        of: find.text('10 页'),
        matching: find.byType(FilledButton),
      );
      expect(tester.widget<FilledButton>(back).onPressed, isNull);
      await press(tester, '再读 10 页');
      expect(find.text('5%'), findsOneWidget);
    },
  );

  testWidgets(
    'two edits before a frame use live progress and keep the app intact',
    (tester) async {
      await pumpReader(tester, const Size(414, 810));
      final app = tester.widget<MaterialApp>(find.byType(MaterialApp));
      final toolbar = tester.widget<Text>(find.text('拾页'));
      final quote = tester.widget<Text>(find.text('等海面静下来，就能听见远方的回音。'));
      final button = find.ancestor(
        of: find.text('再读 10 页'),
        matching: find.byType(FilledButton),
      );
      final next = tester.widget<FilledButton>(button).onPressed!;
      next();
      next();
      await tester.pumpAndSettle();
      expect(find.text('140'), findsOneWidget);
      expect(find.text('70%'), findsOneWidget);
      expect(tester.widget<MaterialApp>(find.byType(MaterialApp)), same(app));
      expect(tester.widget<Text>(find.text('拾页')), same(toolbar));
      expect(tester.widget<Text>(find.text(quote.data!)), same(quote));
      await press(tester, '再读 10 页');
      expect(find.text('灯塔亮起来时，归途也有了形状。'), findsOneWidget);
      await press(tester, '10 页');
      await tester.tap(find.byTooltip('切换夜间'));
      await tester.pumpAndSettle();
      expect(find.byTooltip('切换日间'), findsOneWidget);
      expect(find.text('140'), findsOneWidget);
      expect(tester.takeException(), isNull);
    },
  );

  testWidgets(
    'Flutter themes follow the reader without leaking local defaults',
    (tester) async {
      await pumpReader(tester, const Size(414, 810));
      for (final dark in [false, true]) {
        final accent = Color(dark ? 0xFF89D6BF : 0xFF176F61);
        final toolbar = tester.element(find.text('拾页'));
        final theme = Theme.of(toolbar);
        expect(theme.brightness, dark ? Brightness.dark : Brightness.light);
        expect(theme.colorScheme.primary, accent);
        expect(
          tester.widget<Text>(find.text('拾页')).style,
          theme.textTheme.titleLarge,
        );
        expect(
          IconTheme.of(tester.element(find.byIcon(Icons.auto_stories_rounded)))
              .size,
          25,
        );

        final bookmark = IconTheme.of(
          tester.element(find.byIcon(Icons.bookmark_rounded)),
        );
        expect(bookmark.color, accent);
        expect(bookmark.size, 16);
        final note = tester.element(find.text('书中摘句'));
        expect(DefaultTextStyle.of(note).style.color, accent);
        expect(DefaultTextStyle.of(toolbar).style.color, isNot(accent));
        final rendered = tester.widget<RichText>(
          find.descendant(
            of: find.text('书中摘句'),
            matching: find.byType(RichText),
          ),
        );
        expect(rendered.text.style?.fontSize, 13);
        expect(rendered.text.style?.color, accent);
        final next = find.ancestor(
          of: find.text('再读 10 页'),
          matching: find.byType(FilledButton),
        );
        expect(tester.widget<FilledButton>(next).style, isNull);
        expect(
          FilledButtonTheme.of(tester.element(next)).style!.backgroundColor!
              .resolve({}),
          accent,
        );
        final cover = find.ancestor(
          of: find.text('海风来信'),
          matching: find.byType(Positioned),
        );
        expect(tester.widget<Positioned>(cover.first).left, 24);
        if (!dark) {
          await tester.tap(find.byTooltip('切换夜间'));
          await tester.pumpAndSettle();
        }
      }
      expect(tester.takeException(), isNull);
    },
  );

  testWidgets('narrow portrait scrolls and landscape keeps state', (
    tester,
  ) async {
    await pumpReader(tester, const Size(320, 560));
    await press(tester, '再读 10 页');
    tester.view.physicalSize = const Size(900, 560);
    await tester.pumpAndSettle();
    expect(find.text('130'), findsOneWidget);
    expect(tester.takeException(), isNull);
  });
}

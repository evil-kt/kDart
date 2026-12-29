import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:kflutter_counter/kotlin.g.dart' as kt;

void main() {
  testWidgets('typed modifiers, conditional children and repeated updates', (
    tester,
  ) async {
    await tester.pumpWidget(kt.App());
    expect(find.text('Reset'), findsNothing);
    final heading = tester.widget<Text>(find.text('Counter'));
    final style = heading.style!;
    expect(style.fontWeight, FontWeight.bold);
    expect(style.fontSize, 26);
    final column = find
        .ancestor(
          of: find.byKey(const ValueKey('add')),
          matching: find.byType(Column),
        )
        .first;
    final initial = tester.widget<Column>(column);
    expect(initial.children.length, 2);
    Widget? originalReset;
    Column? withReset;
    for (var count = 0; count < 3; count++) {
      await tester.tap(find.byKey(const ValueKey('add')));
      await tester.pumpAndSettle();
      expect(find.text('Count: ${count + 1}'), findsOneWidget);
      expect(tester.widget<Text>(find.text('Counter')), same(heading));
      final reset = find.byKey(const ValueKey('reset'));
      expect(reset, findsOneWidget);
      originalReset ??= tester.widget(reset);
      withReset ??= tester.widget<Column>(column);
      expect(withReset.children.length, 3);
      expect(tester.widget<Column>(column), same(withReset));
      expect(tester.widget(reset), same(originalReset));
    }
    await tester.tap(find.text('Reset'));
    await tester.pumpAndSettle();
    expect(find.text('Count: 0'), findsOneWidget);
    expect(find.text('Reset'), findsNothing);
    expect(tester.widget<Column>(column).children.length, 2);
  });

  testWidgets('nearest Theme and state-dependent FilledButtonTheme', (
    tester,
  ) async {
    await tester.pumpWidget(kt.App());
    final outer = Theme.of(tester.element(find.byType(Scaffold)));
    final inner = Theme.of(tester.element(find.text('Counter')));
    expect(outer.colorScheme.primary, const Color(0xff3e4095));
    expect(inner.colorScheme.primary, const Color(0xff176f61));
    final title = tester.widget<Text>(find.text('Counter')).style!;
    expect(title.color, inner.colorScheme.primary);
    expect(title.letterSpacing, 1.5);
    expect(title.fontSize, 26);
    final flex = find.ancestor(
      of: find.text('Counter'),
      matching: find.byType(Flexible),
    );
    expect(tester.widget<Flexible>(flex.first).fit, FlexFit.loose);
    final add = find.byType(FilledButton);
    final style = FilledButtonTheme.of(tester.element(add)).style!;
    final color = style.backgroundColor!;
    expect(color.resolve({}), const Color(0xff176f61));
    expect(color.resolve({WidgetState.hovered}), const Color(0xff09584c));
    expect(color.resolve({WidgetState.focused}), const Color(0xff196755));
    expect(
      color.resolve({WidgetState.pressed, WidgetState.hovered}),
      const Color(0xff003830),
    );
    expect(
      color.resolve({WidgetState.disabled, WidgetState.pressed}),
      const Color(0xff888888),
    );
    await tester.tap(add);
    await tester.pumpAndSettle();
    final reset = find.ancestor(
      of: find.text('Reset'),
      matching: find.byType(FilledButton),
    );
    expect(
      tester.widget<FilledButton>(reset).style!.backgroundColor!.resolve({}),
      const Color(0xff4d5260),
    );
    expect(
      FilledButtonTheme.of(tester.element(reset)).style!.backgroundColor!
          .resolve({}),
      const Color(0xff176f61),
    );
    expect(tester.takeException(), isNull);
  });

  testWidgets('two mounted Views own independent state', (tester) async {
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: Row(
            children: [
              Expanded(child: kt.Counter()),
              Expanded(child: kt.Counter()),
            ],
          ),
        ),
      ),
    );
    expect(find.text('Count: 0'), findsNWidgets(2));
    await tester.tap(find.text('Count: 0').first);
    await tester.pumpAndSettle();
    expect(find.text('Count: 1'), findsOneWidget);
    expect(find.text('Count: 0'), findsOneWidget);
    expect(find.text('Reset'), findsOneWidget);
    await tester.pumpWidget(kt.App());
    await tester.pumpAndSettle();
    expect(find.text('Count: 0'), findsOneWidget);
    expect(find.text('Reset'), findsNothing);
    expect(tester.takeException(), isNull);
  });
}

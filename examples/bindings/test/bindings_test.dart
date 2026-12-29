import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:kflutter_bindings/kflutter.dart' show KEnvironmentKey;
import 'package:kflutter_bindings/kotlin.g.dart' as kt;

void main() {
  Future<void> mount(WidgetTester tester) async {
    tester.view.devicePixelRatio = 1;
    tester.view.physicalSize = const Size(412, 880);
    addTearDown(tester.view.resetPhysicalSize);
    addTearDown(tester.view.resetDevicePixelRatio);
    await tester.pumpWidget(kt.App());
    await tester.pumpAndSettle();
    expect(tester.takeException(), isNull);
  }

  TextEditingController controller(WidgetTester tester) =>
      tester.widget<TextField>(find.byType(TextField)).controller!;

  Future<void> tap(WidgetTester tester, String title) async {
    await tester.ensureVisible(find.text(title));
    await tester.tap(find.text(title));
    await tester.pumpAndSettle();
    expect(tester.takeException(), isNull);
  }

  testWidgets(
    'text and switch write back through a child, and parent changes reach both',
    (tester) async {
      await mount(tester);
      expect(find.text('First  /  en'), findsOneWidget);
      final heading = tester.widget<Text>(find.text('Reading profiles'));
      final toggle = tester.widget<SwitchListTile>(find.byType(SwitchListTile));
      expect(controller(tester).text, 'Ada');
      expect(find.text('Daily reminder on'), findsOneWidget);
      await tester.enterText(find.byType(TextField), 'River');
      await tester.pumpAndSettle();
      expect(find.text('River'), findsNWidgets(2));
      expect(tester.widget<Text>(find.text('Reading profiles')), same(heading));
      expect(
        tester.widget<SwitchListTile>(find.byType(SwitchListTile)),
        same(toggle),
      );
      await tap(tester, 'Daily reminder');
      expect(find.text('Daily reminder off'), findsOneWidget);
      expect(
        tester.widget<SwitchListTile>(find.byType(SwitchListTile)).value,
        isFalse,
      );
      await tap(tester, 'Save');
      expect(find.text('Saves: 1'), findsOneWidget);
      expect(find.text('River'), findsNWidgets(3));
      await tap(tester, 'Clear name (0)');
      expect(controller(tester).text, isEmpty);
      expect(find.text('Guest'), findsOneWidget);
      expect(find.text('River'), findsOneWidget);
    },
  );

  testWidgets(
    'swapping a reference retains local state and writes only to its new target',
    (tester) async {
      await mount(tester);
      final initial = controller(tester);
      await tap(tester, 'Clear name (0)');
      await tester.enterText(find.byType(TextField), 'Alex');
      await tester.pumpAndSettle();
      await tap(tester, 'Switch profile');
      expect(controller(tester), same(initial));
      expect(controller(tester).text, 'Lin');
      expect(find.text('Second  /  en'), findsOneWidget);
      await tap(tester, 'Clear name (1)');
      await tap(tester, 'Switch profile');
      expect(controller(tester).text, 'Alex');
      expect(find.text('Clear name (2)'), findsOneWidget);
      await tap(tester, 'Switch profile');
      expect(controller(tester).text, isEmpty);
      await tester.pumpWidget(const SizedBox());
      expect(() => initial.addListener(() {}), throwsFlutterError);
    },
  );

  testWidgets('unrelated updates preserve selection and input composition', (
    tester,
  ) async {
    await mount(tester);
    await tester.showKeyboard(find.byType(TextField));
    const edit = TextEditingValue(
      text: 'nihao',
      selection: TextSelection.collapsed(offset: 2),
      composing: TextRange(start: 0, end: 5),
    );
    tester.testTextInput.updateEditingValue(edit);
    await tester.pumpAndSettle();
    expect(controller(tester).value, edit);
    tester.widget<SwitchListTile>(find.byType(SwitchListTile)).onChanged!(
      false,
    );
    await tester.pumpAndSettle();
    expect(controller(tester).value, edit);
    expect(find.text('Daily reminder off'), findsOneWidget);
  });

  testWidgets('typed keys distinguish null, defaults and nearest provider', (
    tester,
  ) async {
    final name = KEnvironmentKey<String?>.withDefault('name', 'fallback');
    final tag = KEnvironmentKey<String?>('tag');
    final missing = KEnvironmentKey<int>('missing');
    String? value;
    String? other;
    var builds = 0;
    final leaf = Builder(
      builder: (context) {
        value = name.read(context);
        other = tag.read(context);
        expect(() => missing.read(context), throwsFlutterError);
        builds++;
        return const SizedBox();
      },
    );
    await tester.pumpWidget(tag.provide('x', leaf));
    expect(value, 'fallback');
    expect(other, 'x');
    Widget wrap(String outer, String? inner) =>
        name.provide(outer, tag.provide('y', name.provide(inner, leaf)));
    await tester.pumpWidget(wrap('outer', 'inner'));
    expect(value, 'inner');
    expect(other, 'y');
    final count = builds;
    await tester.pumpWidget(wrap('changed', 'inner'));
    expect(builds, count);
    await tester.pumpWidget(wrap('changed', null));
    expect(value, isNull);
    expect(builds, count + 1);
  });
}

import 'package:cupertino_ui/cupertino_ui.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:transparent/kotlin.g.dart' as app;

void main() {
  testWidgets('imports preserve Dart identity, generic types and callbacks', (
    tester,
  ) async {
    expect(app.imported(), 'Kotlin2');
    await tester.pumpWidget(app.App());
    for (final label in [
      'Imports',
      'Done',
      'A',
      'Stable',
      'Member',
      'first',
      'sized',
      'local: A',
      'row 0: A',
    ]) {
      expect(find.text(label), findsOneWidget);
    }
    final stable = tester.widget(find.text('Stable'));
    final fixed = tester.widget(find.text('Fixed'));
    final untouched = tester.widget(find.text('Static'));
    expect(find.text('Extra'), findsNothing);
    expect(find.text('Local'), findsOneWidget);
    final spinner = find.byType(CupertinoActivityIndicator);
    expect(tester.widget<CupertinoActivityIndicator>(spinner).radius, 17.0);
    await tester.tap(find.text('Select'));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 300));
    expect(tester.widget<CupertinoActivityIndicator>(spinner).radius, 24.0);
    expect(find.text('second'), findsOneWidget);
    expect(find.text('B'), findsOneWidget);
    expect(find.text('row 1: B'), findsOneWidget);
    expect(find.text('local: B'), findsOneWidget);
    expect(tester.widget(find.text('Stable')), same(stable));
    expect(tester.widget(find.text('Fixed')), same(fixed));
    expect(tester.widget(find.text('Static')), same(untouched));
    expect(find.text('Extra'), findsOneWidget);
    await tester.tap(find.text('Alpha'));
    await tester.pump();
    expect(tester.widget<CupertinoActivityIndicator>(spinner).radius, 17.0);
  });
}

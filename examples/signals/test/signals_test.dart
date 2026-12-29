import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:kflutter_signals/kflutter.dart' show KComputed, KSignals;
import 'package:kflutter_signals/kotlin.g.dart' as kt;
import 'package:kflutter_signals/meters.dart';

void main() {
  setUp(() {
    events.clear();
    stats.adjustments = 0;
    daily.value = 60;
    weekend.value = 90;
  });

  testWidgets(
    'a watched bound property works without an observed delegate or parent rebuild',
    (tester) async {
      final log = kt.ReadingLog(10);
      await tester.pumpWidget(
        MaterialApp(home: Scaffold(body: kt.LastEdit(log))),
      );
      await tester.pumpAndSettle();
      expect(events, isEmpty);
      log.advance();
      log.advance();
      await tester.pumpAndSettle();
      expect(find.text('10 to 30 pages'), findsOneWidget);
      expect(events, ['pages:10:30']);
      log.pages = 20;
      log.pages = 30;
      await tester.pumpAndSettle();
      expect(events.length, 1);
      await tester.pumpWidget(const SizedBox());
      log.advance();
      await tester.pump();
      expect(events.length, 1);
      log.dispose();
    },
  );

  testWidgets('changes to an inactive source stop scheduling after rebinding', (
    tester,
  ) async {
    final a = ValueNotifier<int>(0);
    final b = ValueNotifier<int>(10);
    var builds = 0;
    final signals = KSignals(() => builds++);
    final borrowed = signals.observe(a);
    final doubleValue = signals.computed(() => borrowed.current.value * 2);
    Widget body() => Text('${doubleValue.value}');
    signals.build(null, body);
    a.value++;
    a.value++;
    expect(builds, 1);
    signals.build(() => borrowed.replace(b), body);
    expect(doubleValue.value, 20);
    a.value++;
    expect(builds, 1);
    b.value++;
    expect(builds, 2);
    expect(doubleValue.value, 22);
    signals.dispose();
    b.value++;
    expect(builds, 2);
    a.dispose();
    b.dispose();
  });

  test(
    'lazy computed values cache nulls, track nested reads and switch branches',
    () {
      final scope = KSignals(() {});
      final first = scope.cell(true);
      final a = scope.cell<int?>(null);
      final b = scope.cell<int?>(20);
      var evaluations = 0;
      final selected = scope.computed<int?>(() {
        evaluations++;
        return first.value ? a.value : b.value;
      });
      final doubled = scope.computed(() => (selected.value ?? 0) * 2);
      expect(evaluations, 0);
      expect(doubled.value, 0);
      expect(selected.value, isNull);
      b.value = 21;
      expect(doubled.value, 0);
      expect(evaluations, 1);
      first.value = false;
      expect(doubled.value, 42);
      a.value = 7;
      expect(doubled.value, 42);
      expect(evaluations, 2);
      b.value = 23;
      b.value = 25;
      expect(evaluations, 2);
      expect(doubled.value, 50);
      expect(evaluations, 3);
      scope.dispose();
    },
  );

  test(
    'cycle diagnostics and throwing reads restore the previous collector',
    () {
      final scope = KSignals(() {});
      late KComputed<int> cycle;
      cycle = scope.computed(() => cycle.value);
      expect(() => cycle.value, throwsStateError);
      final ready = scope.cell(false);
      final recover = scope.computed(() {
        if (!ready.value) throw StateError('not ready');
        return 1;
      });
      expect(() => recover.value, throwsStateError);
      ready.value = true;
      expect(recover.value, 1);
      scope.dispose();
    },
  );

  test('a Kotlin Observable is a ChangeNotifier and publishes fresh derived values', () {
    final log = kt.ReadingLog(2);
    expect(log, isA<ChangeNotifier>());
    final seen = <int>[];
    expect(log.minutes, 4);
    log.addListener(() => seen.add(log.minutes));
    log.pages = 2;
    log.advance();
    log.pages = 15;
    expect(seen, [24, 30]);
    log.dispose();
  });

  testWidgets(
    'watch coalesces a frame, effect runs once per key and unregisters',
    (tester) async {
      await tester.pumpWidget(kt.App());
      await tester.pumpAndSettle();
      expect(find.text('30 pages left'), findsOneWidget);
      expect(events.where((e) => e.startsWith('pages:')), isEmpty);
      expect(events.where((e) => e.startsWith('minutes:')), ['minutes:60:60']);
      expect(events.where((e) => e.startsWith('start:')), ['start:60']);
      final button = find.ancestor(
        of: find.text('Read 10 pages'),
        matching: find.byType(FilledButton),
      );
      final advance = tester.widget<FilledButton>(button).onPressed!;
      advance();
      advance();
      expect(events.where((e) => e.startsWith('pages:')), isEmpty);
      await tester.pumpAndSettle();
      expect(find.text('50'), findsOneWidget);
      expect(find.text('10 pages left'), findsOneWidget);
      expect(find.text('30 to 50 pages'), findsOneWidget);
      expect(find.text('100 minutes of reading'), findsOneWidget);
      expect(events.where((e) => e.startsWith('pages:')), ['pages:30:50']);
      expect(events.where((e) => e.contains('minutes of reading')), [
        'show:60 minutes of reading',
        'hide:60 minutes of reading',
        'show:100 minutes of reading',
      ]);
      expect(events.where((e) => e.startsWith('start:')), ['start:60']);
      await tester.tap(find.text('Weekend goal'));
      await tester.pumpAndSettle();
      expect(find.text('40 pages left'), findsOneWidget);
      daily.value = 115;
      await tester.pump();
      expect(find.text('40 pages left'), findsOneWidget);
      weekend.value = 110;
      weekend.value = 90;
      await tester.pump();
      await tester.tap(find.text('Adjust goal'));
      await tester.pumpAndSettle();
      expect(find.text('50 pages left'), findsOneWidget);
      expect(find.text('Edits: 1'), findsOneWidget);
      stats.adjusted();
      await tester.pumpAndSettle();
      expect(find.text('Edits: 2'), findsOneWidget);
      await tester.pumpWidget(const SizedBox());
      expect(
        events.where((e) => e.startsWith('start:') || e.startsWith('stop:')),
        ['start:60', 'stop:60', 'start:90', 'stop:90', 'start:100', 'stop:100'],
      );
      expect(
        events.where((e) => e.startsWith('hide:')).last,
        'hide:100 minutes of reading',
      );
      weekend.value = 120;
      await tester.pump();
      expect(tester.takeException(), isNull);
    },
  );

  testWidgets('a reused child follows a replacement model without owning it', (
    tester,
  ) async {
    final a = kt.ReadingLog(5);
    final b = kt.ReadingLog(8);
    Widget host(kt.ReadingLog input) =>
        MaterialApp(home: Scaffold(body: kt.ReadingTime(input)));
    await tester.pumpWidget(host(a));
    await tester.pumpAndSettle();
    final original = tester.state(find.byType(kt.ReadingTime));
    await tester.pumpWidget(host(a));
    await tester.pumpAndSettle();
    expect(events.where((e) => e.startsWith('show:')).length, 1);
    await tester.pumpWidget(host(b));
    await tester.pumpAndSettle();
    expect(tester.state(find.byType(kt.ReadingTime)), same(original));
    expect(find.text('16 minutes of reading'), findsOneWidget);
    final before = events.length;
    a.advance();
    await tester.pump();
    expect(events.length, before);
    b.advance();
    await tester.pumpAndSettle();
    expect(find.text('36 minutes of reading'), findsOneWidget);
    expect(events.where((e) => e.startsWith('minutes:')), [
      'minutes:10:10',
      'minutes:10:16',
      'minutes:16:36',
    ]);
    await tester.pumpWidget(const SizedBox());
    b.advance();
    expect(b.minutes, 56);
    a.dispose();
    b.dispose();
    expect(tester.takeException(), isNull);
  });

  testWidgets(
    'queued effects cancel at disposal, owned and borrowed sources differ',
    (tester) async {
      final signals = KSignals(() {});
      final borrowed = ValueNotifier<int>(1);
      final owned = ValueNotifier<int>(2);
      signals.observe(borrowed);
      signals.own(() => owned);
      signals.effect(null, (scope) => events.add('unexpected'));
      signals.build(null, () => const SizedBox());
      signals.dispose();
      await tester.pump();
      expect(events, isEmpty);
      expect(() => owned.addListener(() {}), throwsFlutterError);
      borrowed.value = 3;
      expect(borrowed.value, 3);
      borrowed.dispose();
    },
  );
}

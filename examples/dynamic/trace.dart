// Demo instrumentation only. These counters have no listeners, so measuring
// a build cannot itself invalidate the widget being measured.
final builds = <String, int>{};
final events = <String>[];
final evaluations = <String>[];

String stamp(String id) {
  evaluations.add(id);
  final n = (builds[id] ?? 0) + 1;
  builds[id] = n;
  return 'BUILD  ${n.toString().padLeft(2, '0')}';
}

void record(String value) => events.add(value);

// Each label counts its own evaluation, independent of the numeric value.
final lastRead = <String, int>{};
String valueStamp(String id, int value) {
  lastRead[id] = value;
  return stamp(id);
}

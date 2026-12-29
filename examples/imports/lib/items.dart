import 'package:flutter/widgets.dart';

export 'model.dart' show Item, first;

// These fixture widgets have no special handling in the Kotlin compiler.
class Inset extends StatelessWidget {
  const Inset(this.child, {super.key});
  final Widget child;

  @override
  Widget build(BuildContext context) =>
      Padding(padding: const EdgeInsets.all(1), child: child);
}

class StoryTile extends StatelessWidget {
  const StoryTile({required this.heading, required this.content, super.key});
  final Widget heading;
  final Widget content;

  @override
  Widget build(BuildContext context) => Row(children: [heading, content]);
}

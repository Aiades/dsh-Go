part of 'skydive_lab_page.dart';

class _SessionMessages extends ConsumerStatefulWidget {
  const _SessionMessages({super.key});

  @override
  ConsumerState<_SessionMessages> createState() => _SessionMessagesState();
}

class _SessionMessagesState extends ConsumerState<_SessionMessages> {
  final _scroll = ScrollController(keepScrollOffset: false);
  bool _expanded = false;
  bool _readingHistory = false;

  @override
  void dispose() {
    _scroll.dispose();
    super.dispose();
  }

  void _latest() {
    if (!_scroll.hasClients) return;
    if (_readingHistory) setState(() => _readingHistory = false);
    _scroll.jumpTo(_scroll.position.maxScrollExtent);
  }

  @override
  Widget build(BuildContext context) {
    final messages = ref.watch(skydiveStateProvider.select((s) => s.messages));
    if (messages.isEmpty) return const SizedBox.shrink();
    final scheme = Theme.of(context).colorScheme;
    final text = Theme.of(context).textTheme;
    final last = messages.last;
    final prompt = last.role == 'assistant' ? messages.where((m) => m.role == 'user').lastOrNull : null;
    final expanded = _expanded && messages.length > 1;
    return Padding(
      key: const ValueKey('skydive-messages-box'),
      padding: const EdgeInsets.only(bottom: 10),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          if (messages.length > 1)
            InkWell(
              key: const ValueKey('skydive-history-toggle'),
              borderRadius: AppShape.radiusMd,
              onTap: () => setState(() {
                _expanded = !expanded;
                _readingHistory = false;
              }),
              child: ConstrainedBox(
                constraints: const BoxConstraints(minHeight: 40),
                child: Row(
                  children: [
                    Expanded(
                      child: Text(
                        expanded || prompt == null ? context.l10n.skydiveTranscript : prompt.text,
                        style: text.bodySmall?.copyWith(color: scheme.onSurfaceVariant),
                        maxLines: 1,
                        overflow: TextOverflow.ellipsis,
                      ),
                    ),
                    const SizedBox(width: 10),
                    Text(
                      expanded ? context.l10n.commonCollapse : context.l10n.skydiveHistory(messages.length),
                      style: text.labelMedium?.copyWith(color: scheme.primary),
                    ),
                    const SizedBox(width: 3),
                    AnimatedRotation(
                      turns: expanded ? 0.5 : 0,
                      duration: AppMotion.of(context, AppMotion.quick),
                      curve: AppMotion.std,
                      child: Icon(AppIcons.expand, size: 15, color: scheme.primary),
                    ),
                  ],
                ),
              ),
            ),
          ExpandReveal(
            open: expanded,
            duration: AppMotion.standard,
            child: Builder(builder: (context) => _history(context, messages)),
          ),
          if (!expanded)
            Padding(
              padding: const EdgeInsets.only(top: 2, bottom: 4),
              child: Text(
                last.text,
                style: text.bodyMedium?.copyWith(height: 1.45),
                maxLines: messages.length > 1 ? 4 : null,
                overflow: messages.length > 1 ? TextOverflow.ellipsis : null,
              ),
            ),
        ],
      ),
    );
  }

  Widget _history(BuildContext context, List<SkydiveMessage> messages) {
    final groups = <List<SkydiveMessage>>[];
    for (final entry in messages) {
      final previous = groups.lastOrNull?.last;
      if (entry != messages.last &&
          entry.role == 'assistant' &&
          previous != null &&
          previous.role == entry.role &&
          previous.at.millisecondsSinceEpoch ~/ 60000 == entry.at.millisecondsSinceEpoch ~/ 60000) {
        groups.last.add(entry);
      } else {
        groups.add([entry]);
      }
    }
    return Column(
      children: [
        NotificationListener<ScrollMetricsNotification>(
          onNotification: (_) {
            // A longer caption may change the scroll extent without a new message.
            if (!_readingHistory) _latest();
            return false;
          },
          child: NotificationListener<ScrollUpdateNotification>(
            onNotification: (event) {
              final reading = event.metrics.extentAfter > 12;
              if (_readingHistory != reading) setState(() => _readingHistory = reading);
              return false;
            },
            child: ConstrainedBox(
              constraints: const BoxConstraints(maxHeight: 210),
              child: ScrollEdgeFade(
                child: ListView.separated(
                  key: const ValueKey('skydive-history'),
                  controller: _scroll,
                  shrinkWrap: true,
                  padding: const EdgeInsets.symmetric(vertical: 4),
                  itemCount: groups.length,
                  separatorBuilder: (_, _) => const SizedBox(height: 8),
                  itemBuilder: (_, i) => _TranscriptLine(group: groups[i], latest: i == groups.length - 1),
                ),
              ),
            ),
          ),
        ),
        ExpandReveal(
          open: _readingHistory,
          duration: AppMotion.quick,
          child: TextButton.icon(
            onPressed: _latest,
            icon: const Icon(AppIcons.scrollToBottom, size: 16),
            label: Text(context.l10n.skydiveLatest),
          ),
        ),
      ],
    );
  }
}

class _TranscriptLine extends StatelessWidget {
  const _TranscriptLine({required this.group, required this.latest});

  final List<SkydiveMessage> group;
  final bool latest;

  @override
  Widget build(BuildContext context) {
    final user = group.first.role == 'user';
    final theme = Theme.of(context);
    final scheme = theme.colorScheme;
    final color = latest
        ? scheme.onSurface
        : user
        ? scheme.primary
        : scheme.onSurfaceVariant;
    return Row(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Expanded(
          child: Text(
            group.map((m) => m.text).join(' · '),
            style: (latest ? theme.textTheme.bodyMedium : theme.textTheme.bodySmall)?.copyWith(
              color: color,
              height: 1.45,
            ),
          ),
        ),
        if (!latest) ...[
          const SizedBox(width: 10),
          Text(
            TimeOfDay.fromDateTime(group.first.at).format(context),
            style: theme.textTheme.labelSmall?.copyWith(color: DshColors.of(context).textTertiary),
          ),
        ],
      ],
    );
  }
}

using System.Text.Json.Serialization;

namespace Hinge.Core;

public sealed record RemoteWorkspaceNote
{
    [JsonPropertyName("id")] public string Id { get; init; } = string.Empty;
    [JsonPropertyName("title")] public string Title { get; init; } = string.Empty;
    [JsonPropertyName("content")] public string Content { get; init; } = string.Empty;
    [JsonPropertyName("updatedAt")] public long UpdatedAt { get; init; }
    [JsonPropertyName("pinned")] public bool Pinned { get; init; }
    [JsonPropertyName("notebook")] public string Notebook { get; init; } = string.Empty;
}

public sealed record RemoteWorkspaceTask
{
    [JsonPropertyName("id")] public string Id { get; init; } = string.Empty;
    [JsonPropertyName("title")] public string Title { get; init; } = string.Empty;
    [JsonPropertyName("completed")] public bool Completed { get; init; }
    [JsonPropertyName("dueAt")] public long? DueAt { get; init; }
    [JsonPropertyName("updatedAt")] public long UpdatedAt { get; init; }
    [JsonPropertyName("important")] public bool Important { get; init; }
    [JsonPropertyName("details")] public string Details { get; init; } = string.Empty;
    [JsonPropertyName("steps")] public string Steps { get; init; } = string.Empty;
}

public enum WorkspaceTaskFilter { Open, Today, Important, Completed }
public enum WorkspaceTaskGroup { Overdue, Today, Later, Undated, Completed }

public static class WorkspaceOrganizer
{
    // A null filter means all books. An empty string selects only unfiled notes.
    public static IEnumerable<RemoteWorkspaceNote> Notes(
        IEnumerable<RemoteWorkspaceNote> notes, string? notebook, string search)
    {
        var term = search.Trim();
        return notes.Where(note => (notebook == null || (note.Notebook?.Trim() ?? "") == notebook) &&
                                  (Matches(note.Title, term) || Matches(note.Content, term) || Matches(note.Notebook, term)))
            .OrderByDescending(note => note.Pinned)
            .ThenByDescending(note => note.UpdatedAt);
    }

    public static DateTimeOffset? LocalTime(long? milliseconds) =>
        milliseconds is >= -62135596800000L and <= 253402300799999L
            ? DateTimeOffset.FromUnixTimeMilliseconds(milliseconds.Value).ToLocalTime()
            : null;

    public static WorkspaceTaskGroup Group(RemoteWorkspaceTask task, DateTime today)
    {
        if (task.Completed) return WorkspaceTaskGroup.Completed;
        if (LocalTime(task.DueAt) is not { } due) return WorkspaceTaskGroup.Undated;
        if (due.Date == today.Date) return WorkspaceTaskGroup.Today;
        return due.Date < today.Date ? WorkspaceTaskGroup.Overdue : WorkspaceTaskGroup.Later;
    }

    public static IEnumerable<IGrouping<WorkspaceTaskGroup, RemoteWorkspaceTask>> Tasks(
        IEnumerable<RemoteWorkspaceTask> tasks, WorkspaceTaskFilter filter, string search, DateTime today)
    {
        var term = search.Trim();
        var results = tasks.Where(task =>
            task.Completed == (filter == WorkspaceTaskFilter.Completed) &&
            (filter != WorkspaceTaskFilter.Important || task.Important) &&
            (filter != WorkspaceTaskFilter.Today || Group(task, today) == WorkspaceTaskGroup.Today) &&
            (Matches(task.Title, term) || Matches(task.Details, term) || Matches(task.Steps, term)));
        var sorted = filter == WorkspaceTaskFilter.Completed
            ? results.OrderByDescending(task => task.UpdatedAt)
            : results.OrderBy(task => LocalTime(task.DueAt)?.Date ?? DateTime.MaxValue)
                .ThenByDescending(task => task.Important)
                .ThenByDescending(task => task.UpdatedAt);
        return sorted.GroupBy(task => Group(task, today));
    }

    private static bool Matches(string? value, string term) =>
        term.Length == 0 || value?.Contains(term, StringComparison.OrdinalIgnoreCase) == true;
}

public readonly record struct WorkspaceCheck(string Label, bool Done, int Marker);

public static class WorkspaceChecklist
{
    private static readonly char[] Newline = ['\r', '\n'];
    private static readonly char[] Indent = [' ', '\t'];

    // Marker offsets point into the original text, including mixed CRLF, CR and LF line endings.
    public static IEnumerable<WorkspaceCheck> Read(string? source, bool steps)
    {
        if (string.IsNullOrEmpty(source)) yield break;
        var start = 0;
        while (start < source.Length)
        {
            var end = source.IndexOfAny(Newline, start);
            if (end < 0) end = source.Length;
            var line = source[start..end].TrimStart(Indent);
            var offset = end - line.Length;
            if (line.Length >= 5 && line.StartsWith("- [", StringComparison.Ordinal)
                && line[3] is 'x' or 'X' or ' ' && line[4] == ']' && (line.Length == 5 || line[5] is ' ' or '\t'))
            {
                yield return new WorkspaceCheck(line.Length == 5 ? "" : line[6..], line[3] != ' ', offset + 3);
            }
            else if (steps && !string.IsNullOrWhiteSpace(line))
            {
                yield return new WorkspaceCheck(source[start..end], false, -1);
            }
            start = end + 1;
        }
    }

    public static string SetNoteCheck(string source, WorkspaceCheck check, bool done)
    {
        if (check.Marker < 0 || check.Marker >= source.Length) return source;
        return source.Remove(check.Marker, 1).Insert(check.Marker, done ? "x" : " ");
    }
}

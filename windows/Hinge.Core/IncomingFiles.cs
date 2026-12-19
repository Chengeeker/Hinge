namespace Hinge.Core;

internal static class IncomingFiles
{
    // File.Move without overwrite is the final, race-safe claim on a filename.
    internal static string Publish(string partial, string requested, Action<string>? beforeMove = null)
    {
        string directory = Path.GetDirectoryName(requested)!;
        string stem = Path.GetFileNameWithoutExtension(requested);
        string extension = Path.GetExtension(requested);
        for (int i = 0; i <= 9999; i++)
        {
            string target = i == 0 ? requested : Path.Combine(directory, $"{stem} ({i}){extension}");
            if (File.Exists(target) || Directory.Exists(target)) continue;
            beforeMove?.Invoke(target);
            try
            {
                File.Move(partial, target, overwrite: false);
                return target;
            }
            catch (IOException) when (File.Exists(target) || Directory.Exists(target)) { }
        }
        throw new IOException("同名文件过多，请更换接收目录。");
    }
}

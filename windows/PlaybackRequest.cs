using System;
using System.IO;
using System.Text;
using System.Text.RegularExpressions;

internal static class PlaybackRequest
{
    internal static bool Regular(string path) { return (File.GetAttributes(path) & FileAttributes.ReparsePoint) == 0; }

    static readonly Regex Request = new Regex(@"^mu-([a-f0-9]{32})-([a-f0-9]{32})\.(mp3|m4a|aac|flac|ogg|opus|wav)\.play\.txt$", RegexOptions.CultureInvariant);
    static readonly Regex Owned = new Regex(@"^mu-[a-f0-9]{32}-[a-f0-9]{32}\.(bin|ack\.txt|(mp3|m4a|aac|flac|ogg|opus|wav)(\.play\.txt)?)$", RegexOptions.CultureInvariant);

    internal static void CleanOldRequests(string dir)
    {
        foreach (string target in new[] { dir, Path.Combine(dir, "Played") }) {
            if (!Directory.Exists(target) || !Regular(target)) continue;
            foreach (string file in Directory.GetFiles(target, "mu-*")) {
                if (Owned.IsMatch(Path.GetFileName(file)) && Regular(file) && File.GetLastWriteTimeUtc(file) < DateTime.UtcNow.AddDays(-1))
                    try { File.Delete(file); } catch (IOException) { } catch (UnauthorizedAccessException) { }
            }
        }
    }

    internal static string Dispatch(string exchange, string session, string request, Action<string> openAudio)
    {
        Match match = Request.Match(Path.GetFileName(request));
        if (!match.Success || match.Groups[1].Value != session || !Regular(request)) return null;
        string stem = "mu-" + session + "-" + match.Groups[2].Value;
        string ext = match.Groups[3].Value, name = stem + "." + ext;
        string audio = Path.Combine(exchange, stem + ".bin");
        string ack = Path.Combine(exchange, stem + ".ack.txt");
        string result = "error", message;
        try {
            if (!Regular(audio) || !AudioHeader(audio, ext)) throw new InvalidDataException("קובץ השמע אינו תקין");
            string played = Path.Combine(exchange, "Played");
            Directory.CreateDirectory(played);
            if (!Regular(played)) throw new IOException("תיקיית ההשמעה אינה תקינה");
            string local = Path.Combine(played, name);
            File.Move(audio, local);
            try {
                openAudio(local);
            } catch { File.Delete(local); throw; }
            message = "השיר נשלח לנגן ברירת המחדל של Windows"; result = "opened";
        } catch (Exception ex) { message = "פתיחת השיר נכשלה. " + ex.Message; }
        File.Delete(request);
        string temporary = ack + ".tmp";
        using (var output = new FileStream(temporary, FileMode.CreateNew, FileAccess.Write, FileShare.None)) {
            byte[] bytes = Encoding.ASCII.GetBytes(result); output.Write(bytes, 0, bytes.Length);
        }
        File.Move(temporary, ack);
        return message;
    }

    internal static bool AudioHeader(string file, string ext)
    {
        byte[] b = new byte[12];
        using (var input = File.OpenRead(file)) {
            int count = 0, read;
            while (count < b.Length && (read = input.Read(b, count, b.Length - count)) > 0) count += read;
            if (count < b.Length) return false;
        }
        string h = Encoding.ASCII.GetString(b);
        switch (ext) {
            case "mp3": return h.StartsWith("ID3", StringComparison.Ordinal) || (b[0] == 255 && (b[1] & 224) == 224);
            case "aac": return (b[0] == 255 && (b[1] & 246) == 240) || h.StartsWith("ADIF", StringComparison.Ordinal) || h.StartsWith("ID3", StringComparison.Ordinal);
            case "m4a": return h.Substring(4, 4) == "ftyp";
            case "flac": return h.Substring(0, 4) == "fLaC" || h.StartsWith("ID3", StringComparison.Ordinal);
            case "ogg": case "opus": return h.Substring(0, 4) == "OggS";
            case "wav": return (h.Substring(0, 4) == "RIFF" || h.Substring(0, 4) == "RF64") && h.Substring(8, 4) == "WAVE";
            default: return false;
        }
    }
}

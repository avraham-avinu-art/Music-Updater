using System;
using System.IO;
using System.Linq;
using System.Diagnostics;

internal static class PlaybackProtocolTest
{
    static int Main(string[] args)
    {
        string root = Path.Combine(Path.GetTempPath(), "music-player-test-" + Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(root);
        try {
            string session = Guid.NewGuid().ToString("N");
            // PCM 8 kHz mono, one tenth of a second of silence.
            byte[] wav;
            using (var stream = new MemoryStream())
            using (var writer = new BinaryWriter(stream)) {
                writer.Write(new[] { 'R', 'I', 'F', 'F' }); writer.Write(836);
                writer.Write(new[] { 'W', 'A', 'V', 'E', 'f', 'm', 't', ' ' }); writer.Write(16);
                writer.Write((short)1); writer.Write((short)1); writer.Write(8000); writer.Write(8000);
                writer.Write((short)1); writer.Write((short)8); writer.Write(new[] { 'd', 'a', 't', 'a' });
                writer.Write(800); writer.Write(new byte[800]); writer.Flush(); wav = stream.ToArray();
            }
            int opened = 0;
            Action<string> launch = path => {
                if (!File.ReadAllBytes(path).SequenceEqual(wav) || Path.GetExtension(path) != ".wav")
                    throw new InvalidDataException();
                if (Array.IndexOf(args, "--system-player") >= 0)
                    using (Process player = Process.Start(new ProcessStartInfo(path) { UseShellExecute = true, Verb = "open" })) { }
                opened++;
            };
            foreach (bool valid in new[] { true, false }) {
                string stem = Path.Combine(root, "mu-" + session + "-" + Guid.NewGuid().ToString("N"));
                File.WriteAllBytes(stem + ".bin", valid ? wav : new byte[100]);
                string ticket = stem + ".wav.play.txt"; File.WriteAllText(ticket, "");
                if (PlaybackRequest.Dispatch(root, Guid.NewGuid().ToString("N"), ticket, launch) != null) return 2;
                PlaybackRequest.Dispatch(root, session, ticket, launch);
                if (File.Exists(ticket) || File.ReadAllText(stem + ".ack.txt") != (valid ? "opened" : "error")) return 3;
            }
            if (opened != 1) return 4;
            Console.WriteLine("Playback request, audio bytes, acknowledgement and invalid-media rejection passed.");
            return 0;
        } finally {
            try { Directory.Delete(root, true); } catch (IOException) { }
        }
    }
}

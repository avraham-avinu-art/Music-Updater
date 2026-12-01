using System;
using System.Diagnostics;
using System.Drawing;
using System.IO;
using System.Text;
using System.Windows.Forms;

internal sealed class PlayerWindow : Form
{
    const string FolderName = "MusicUpdater-Player";
    readonly Label status = new Label();
    readonly Timer poll = new Timer { Interval = 500 };
    readonly string config = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "MusicUpdaterPlayer", "folder.txt");
    string exchange, session;
    FileStream lease;

    [STAThread]
    static void Main()
    {
        Application.EnableVisualStyles();
        Application.SetCompatibleTextRenderingDefault(false);
        Application.Run(new PlayerWindow());
    }

    PlayerWindow()
    {
        Text = "מעדכן music — נגן Windows";
        ClientSize = new Size(490, 205);
        MinimumSize = new Size(440, 230);
        RightToLeft = RightToLeft.Yes;
        RightToLeftLayout = true;
        Font = new Font("Segoe UI", 10);
        var layout = new FlowLayoutPanel { Dock = DockStyle.Fill, FlowDirection = FlowDirection.TopDown, WrapContents = false, Padding = new Padding(16), AutoScroll = true };
        var intro = new Label { Text = "בחרו תיקייה שהאמולטור יכול לגשת אליה. במסך הספרייה באפליקציה לחצו על ״חיבור לנגן Windows״ ובחרו את אותה תיקייה. השאירו חלון זה פתוח בזמן הניגון.", Size = new Size(425, 68) };
        var choose = new Button { Text = "בחירת תיקייה משותפת", AutoSize = true };
        status.Size = new Size(425, 54);
        status.Text = "ממתין לבחירת תיקייה";
        choose.Click += delegate {
            using (var picker = new FolderBrowserDialog { Description = "בחרו את התיקייה המשותפת עם האפליקציה" })
                if (picker.ShowDialog(this) == DialogResult.OK) Connect(picker.SelectedPath);
        };
        layout.Controls.Add(intro); layout.Controls.Add(choose); layout.Controls.Add(status);
        Controls.Add(layout);
        poll.Tick += delegate { ProcessRequests(); };
        Shown += delegate {
            try { if (File.Exists(config)) Connect(File.ReadAllText(config)); }
            catch (IOException) { status.Text = "בחרו מחדש את התיקייה המשותפת"; }
        };
        FormClosed += delegate { Disconnect(); };
    }

    void Connect(string selected)
    {
        Disconnect();
        try {
            var parent = new DirectoryInfo(Path.GetFullPath(selected));
            if (!parent.Exists) throw new DirectoryNotFoundException();
            string dir = parent.Name.Equals(FolderName, StringComparison.OrdinalIgnoreCase) ? parent.FullName : Path.Combine(parent.FullName, FolderName);
            Directory.CreateDirectory(dir);
            if (!PlaybackRequest.Regular(dir)) throw new IOException("בחרו תיקייה רגילה");
            string stamp = Path.Combine(dir, "player-session.txt");
            if (File.Exists(stamp) && !PlaybackRequest.Regular(stamp)) throw new IOException("קובץ חיבור לא תקין");
            string lockPath = Path.Combine(dir, "player-session.lock");
            if (File.Exists(lockPath) && !PlaybackRequest.Regular(lockPath)) throw new IOException("קובץ חיבור לא תקין");
            var active = new FileStream(lockPath, FileMode.OpenOrCreate, FileAccess.Write, FileShare.None);
            lease = active; exchange = dir; session = Guid.NewGuid().ToString("N");
            File.WriteAllText(stamp, session, Encoding.ASCII);
            Directory.CreateDirectory(Path.GetDirectoryName(config)); File.WriteAllText(config, parent.FullName);
            PlaybackRequest.CleanOldRequests(dir);
            poll.Start();
            status.Text = "מוכן לניגון מהספרייה" + Environment.NewLine + parent.FullName;
        } catch (Exception ex) {
            Disconnect();
            status.Text = "החיבור נכשל. בדקו שהתיקייה זמינה ושחלון חיבור אחר אינו משתמש בה. " + ex.Message;
        }
    }

    void Disconnect()
    {
        poll.Stop();
        string dir = exchange, old = session;
        exchange = null; session = null;
        if (dir != null) try {
            string stamp = Path.Combine(dir, "player-session.txt");
            if (File.ReadAllText(stamp) == old) File.Delete(stamp);
        } catch (IOException) { } catch (UnauthorizedAccessException) { }
        if (lease != null) { lease.Dispose(); lease = null; }
    }

    void ProcessRequests()
    {
        try {
            foreach (string request in Directory.GetFiles(exchange, "mu-" + session + "-*.play.txt")) {
                string message = PlaybackRequest.Dispatch(exchange, session, request, path => {
                    using (Process player = Process.Start(new ProcessStartInfo(path) { UseShellExecute = true, Verb = "open" })) { }
                });
                if (message != null) status.Text = message;
            }
        } catch (IOException) { } catch (UnauthorizedAccessException) { status.Text = "בדקו את הגישה לתיקייה המשותפת"; }
    }
}

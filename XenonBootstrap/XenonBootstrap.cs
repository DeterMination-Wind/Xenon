using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.IO.Compression;
using System.Security.Cryptography;
using System.Text;
using System.Threading;
using System.Windows.Forms;

internal static class XenonBootstrap
{
    private const string PayloadMagic = "XENONPAYLOADV1!!";
    private const string BundleDirectoryName = "Xenon.bundle";
    private const string LauncherRelativePath = "Xenon\\Xenon.exe";
    private const string PayloadStampFileName = ".payload.sha256";
    private const string ExtractOnlyArgument = "--bootstrap-extract-only";
    private const string PrintLauncherArgument = "--bootstrap-print-launcher";
    private static readonly Encoding PayloadEncoding = Encoding.ASCII;

    [STAThread]
    private static int Main(string[] args)
    {
        try
        {
            string executablePath = GetExecutablePath();
            PayloadFooter footer = PayloadFooter.Read(executablePath);
            if (args.Length == 2 && args[0] == "--bootstrap-apply-to")
            {
                ApplyUpdate(executablePath, footer, Path.GetFullPath(args[1]));
                return 0;
            }
            string executableDirectory = Path.GetDirectoryName(executablePath);
            string bundleDirectory = Path.Combine(executableDirectory, BundleDirectoryName);
            string launcherPath = EnsureBundle(executablePath, footer, bundleDirectory);

            bool extractOnly = ContainsArgument(args, ExtractOnlyArgument);
            bool printLauncher = ContainsArgument(args, PrintLauncherArgument);
            string[] forwardedArguments = FilterArguments(args);

            if (printLauncher)
            {
                Console.Out.WriteLine(launcherPath);
            }

            if (extractOnly)
            {
                return 0;
            }

            LaunchLauncher(launcherPath, forwardedArguments, executablePath, null).Dispose();
            return 0;
        }
        catch (Exception exception)
        {
            if (!Environment.UserInteractive || ContainsArgument(args, ExtractOnlyArgument))
            {
                Console.Error.WriteLine(exception.ToString());
                return 1;
            }
            MessageBox.Show(
                exception.Message,
                "Xenon Bootstrap",
                MessageBoxButtons.OK,
                MessageBoxIcon.Error);
            return 1;
        }
    }

    private static string GetExecutablePath()
    {
        string executablePath = Application.ExecutablePath;
        if (!string.IsNullOrEmpty(executablePath))
        {
            return Path.GetFullPath(executablePath);
        }

        using (Process process = Process.GetCurrentProcess())
        {
            if (process.MainModule == null || string.IsNullOrEmpty(process.MainModule.FileName))
            {
                throw new InvalidOperationException("Unable to resolve bootstrap executable path.");
            }

            return Path.GetFullPath(process.MainModule.FileName);
        }
    }

    private static bool ContainsArgument(string[] args, string target)
    {
        for (int i = 0; i < args.Length; i++)
        {
            if (string.Equals(args[i], target, StringComparison.Ordinal))
            {
                return true;
            }
        }

        return false;
    }

    private static string[] FilterArguments(string[] args)
    {
        List<string> filtered = new List<string>();
        for (int i = 0; i < args.Length; i++)
        {
            string argument = args[i];
            if (string.Equals(argument, ExtractOnlyArgument, StringComparison.Ordinal) ||
                string.Equals(argument, PrintLauncherArgument, StringComparison.Ordinal))
            {
                continue;
            }

            filtered.Add(argument);
        }

        return filtered.ToArray();
    }

    private static string ComputeDirectoryMutexKey(string bundleDirectory)
    {
        string normalized = Path.GetFullPath(bundleDirectory).TrimEnd(Path.DirectorySeparatorChar, Path.AltDirectorySeparatorChar).ToUpperInvariant();
        using (SHA256 sha256 = SHA256.Create())
        {
            byte[] hash = sha256.ComputeHash(Encoding.UTF8.GetBytes(normalized));
            return BitConverter.ToString(hash, 0, 8).Replace("-", string.Empty);
        }
    }

    private static string EnsureBundle(string executablePath, PayloadFooter footer, string bundleDirectory)
    {
        string launcherPath = Path.Combine(bundleDirectory, LauncherRelativePath);
        string mutexName = "Local\\XenonBootstrap_" + ComputeDirectoryMutexKey(bundleDirectory);
        bool hasHandle = false;

        using (Mutex mutex = new Mutex(false, mutexName))
        {
            try
            {
                try
                {
                    hasHandle = mutex.WaitOne(TimeSpan.FromMinutes(5));
                }
                catch (AbandonedMutexException)
                {
                    // Previous owner terminated unexpectedly; this thread now owns the mutex.
                    hasHandle = true;
                }
                if (!hasHandle)
                {
                    throw new IOException("Timed out while waiting for the Xenon bundle lock.");
                }

                if (!IsBundleValid(executablePath, footer, bundleDirectory))
                {
                    ExtractBundle(executablePath, footer, bundleDirectory);
                }
            }
            finally
            {
                if (hasHandle)
                {
                    mutex.ReleaseMutex();
                }
            }
        }

        if (!File.Exists(launcherPath))
        {
            throw new FileNotFoundException("Extracted Xenon launcher was not found.", launcherPath);
        }

        return launcherPath;
    }

    // A matching stamp only identifies the release. Also check the extracted
    // files against its payload so that partial copies can heal on next launch.
    private static bool IsBundleValid(string executablePath, PayloadFooter footer, string bundleDirectory)
    {
        string stampPath = Path.Combine(bundleDirectory, PayloadStampFileName);
        if (!File.Exists(stampPath))
        {
            return false;
        }

        try
        {
            string actualHash = File.ReadAllText(stampPath, PayloadEncoding).Trim();
            if (!string.Equals(actualHash, footer.PayloadHashHex, StringComparison.OrdinalIgnoreCase))
            {
                return false;
            }

            using (FileStream file = File.OpenRead(executablePath))
            using (BoundedStream payload = new BoundedStream(file, footer.PayloadOffset, footer.PayloadLength))
            using (ZipArchive archive = new ZipArchive(payload, ZipArchiveMode.Read))
            using (SHA256 sha = SHA256.Create())
            {
                ZipArchiveEntry index = archive.GetEntry("Xenon/.app-sha256");
                if (index == null) return false;
                Dictionary<string, string> hashes = new Dictionary<string, string>(StringComparer.Ordinal);
                using (StreamReader reader = new StreamReader(index.Open(), Encoding.UTF8))
                {
                    string line;
                    while ((line = reader.ReadLine()) != null)
                    {
                        if (line.Length <= 66) return false;
                        hashes[line.Substring(66)] = line.Substring(0, 64);
                    }
                }
                foreach (ZipArchiveEntry entry in archive.Entries)
                {
                    if (string.IsNullOrEmpty(entry.Name))
                    {
                        continue;
                    }
                    string name = entry.FullName.Replace('\\', '/');
                    string cached = ResolveEntryPath(entry, bundleDirectory);
                    FileInfo info = new FileInfo(cached);
                    if (!info.Exists || info.Length != entry.Length)
                    {
                        return false;
                    }

                    // Compare application files byte-for-byte by digest. For the
                    // much larger runtime image, only check presence and size.
                    if (name.StartsWith("Xenon/app/", StringComparison.OrdinalIgnoreCase) ||
                        string.Equals(name, "Xenon/Xenon.exe", StringComparison.OrdinalIgnoreCase))
                    {
                        string expected;
                        if (!hashes.TryGetValue(name, out expected)) return false;
                        using (Stream local = new FileStream(cached, FileMode.Open, FileAccess.Read,
                            FileShare.ReadWrite | FileShare.Delete))
                        {
                            string digest = BitConverter.ToString(sha.ComputeHash(local)).Replace("-", "");
                            if (!string.Equals(expected, digest, StringComparison.OrdinalIgnoreCase))
                            {
                                return false;
                            }
                        }
                    }
                }
            }
            return true;
        }
        catch (IOException)
        {
            return false;
        }
    }

    private static void ExtractBundle(string executablePath, PayloadFooter footer, string bundleDirectory)
    {
        string temporaryDirectory = bundleDirectory + ".tmp-" + Guid.NewGuid().ToString("N");
        // Never remove an unrelated .old folder or overwrite a previous recovery copy.
        string backupDirectory = bundleDirectory + ".old-" + Guid.NewGuid().ToString("N");
        List<string> migrated = new List<string>();

        Directory.CreateDirectory(temporaryDirectory);
        try
        {
            using (FileStream executableStream = new FileStream(executablePath, FileMode.Open, FileAccess.Read, FileShare.Read))
            using (BoundedStream payloadStream = new BoundedStream(executableStream, footer.PayloadOffset, footer.PayloadLength))
            {
                using (SHA256 sha256 = SHA256.Create())
                {
                    byte[] actualBytes = sha256.ComputeHash(payloadStream);
                    string actualHashHex = BitConverter.ToString(actualBytes).Replace("-", string.Empty);
                    if (!string.Equals(actualHashHex, footer.PayloadHashHex, StringComparison.OrdinalIgnoreCase))
                    {
                        throw new IOException("Embedded Xenon payload SHA-256 verification failed.");
                    }
                }
                payloadStream.Seek(0, SeekOrigin.Begin);
                using (ZipArchive archive = new ZipArchive(payloadStream, ZipArchiveMode.Read))
                {
                    foreach (ZipArchiveEntry entry in archive.Entries)
                    {
                        ExtractEntry(entry, temporaryDirectory);
                    }
                }
            }

            if (Directory.Exists(bundleDirectory))
            {
                MoveDirectoryWithRetry(bundleDirectory, backupDirectory);
                // Keep local settings and portable player data live through an upgrade.
                // Unknown user files stay in the recovery directory for manual retrieval.
                foreach (string name in new string[] {
                    @"Xenon\.xenon", @"Xenon\XenonData", @"Xenon\Xenon.portable",
                    @"Xenon\app\.xenon", @"Xenon\app\XenonData", @"Xenon\app\Xenon.portable"
                })
                {
                    if (MoveLocalData(backupDirectory, temporaryDirectory, name))
                    {
                        migrated.Add(name);
                    }
                }
            }
            File.WriteAllText(Path.Combine(temporaryDirectory, PayloadStampFileName), footer.PayloadHashHex, PayloadEncoding);
            MoveDirectoryWithRetry(temporaryDirectory, bundleDirectory);
        }
        catch
        {
            bool restored = true;
            for (int i = migrated.Count - 1; i >= 0; --i)
            {
                try
                {
                    if (!MoveLocalData(temporaryDirectory, backupDirectory, migrated[i]))
                    {
                        restored = false;
                    }
                }
                catch
                {
                    restored = false;
                }
            }
            if (restored)
            {
                TryDeleteDirectory(temporaryDirectory);
            }

            if (!Directory.Exists(bundleDirectory) && Directory.Exists(backupDirectory))
            {
                try
                {
                    Directory.Move(backupDirectory, bundleDirectory);
                }
                catch
                {
                    // Preserve original extraction exception.
                }
            }

            throw;
        }
    }

    private static bool MoveLocalData(string from, string to, string name)
    {
        string source = Path.Combine(from, name);
        string target = Path.Combine(to, name);
        if (Directory.Exists(source))
        {
            MoveDirectoryWithRetry(source, target);
            return true;
        }
        if (File.Exists(source))
        {
            File.Move(source, target);
            return true;
        }
        return false;
    }

    private static void MoveDirectoryWithRetry(string source, string destination)
    {
        // The previous launcher runs from the bundle being replaced. It exits
        // right after starting this process, but Windows keeps the directory
        // locked until then, so retry the swap instead of failing the update.
        DateTime deadline = DateTime.UtcNow.AddSeconds(30);
        while (true)
        {
            try
            {
                Directory.Move(source, destination);
                return;
            }
            catch (IOException)
            {
                if (DateTime.UtcNow >= deadline)
                {
                    throw;
                }

                Thread.Sleep(200);
            }
            catch (UnauthorizedAccessException)
            {
                if (DateTime.UtcNow >= deadline)
                {
                    throw;
                }

                Thread.Sleep(200);
            }
        }
    }

    private static string ResolveEntryPath(ZipArchiveEntry entry, string rootDirectory)
    {
        string rootFullPath = Path.GetFullPath(rootDirectory);
        if (!rootFullPath.EndsWith(Path.DirectorySeparatorChar.ToString(), StringComparison.Ordinal))
        {
            rootFullPath += Path.DirectorySeparatorChar;
        }

        string destinationPath = Path.GetFullPath(Path.Combine(rootDirectory, entry.FullName));
        if (!destinationPath.StartsWith(rootFullPath, StringComparison.OrdinalIgnoreCase))
        {
            throw new IOException("Zip entry escapes extraction directory: " + entry.FullName);
        }

        return destinationPath;
    }

    private static void ExtractEntry(ZipArchiveEntry entry, string rootDirectory)
    {
        string destinationPath = ResolveEntryPath(entry, rootDirectory);
        bool isDirectory = entry.FullName.EndsWith("/", StringComparison.Ordinal) ||
                           entry.FullName.EndsWith("\\", StringComparison.Ordinal);

        if (isDirectory)
        {
            Directory.CreateDirectory(destinationPath);
            return;
        }

        string parentDirectory = Path.GetDirectoryName(destinationPath);
        if (!string.IsNullOrEmpty(parentDirectory))
        {
            Directory.CreateDirectory(parentDirectory);
        }

        using (Stream input = entry.Open())
        using (FileStream output = new FileStream(destinationPath, FileMode.Create, FileAccess.Write, FileShare.None))
        {
            input.CopyTo(output);
        }
    }

    // The downloaded bootstrap runs outside the installed bundle. A helper
    // running its bundled JVM would prevent Windows from replacing that tree.
    private static void ApplyUpdate(string executable, PayloadFooter footer, string target)
    {
        string work = Path.GetFullPath(Environment.GetEnvironmentVariable("XENON_UPDATE_WORK"));
        string directory = Path.GetDirectoryName(target);
        if (!String.Equals(directory, Path.GetDirectoryName(work), StringComparison.OrdinalIgnoreCase)
                || !Path.GetFileName(work).StartsWith(".xenon-update-", StringComparison.Ordinal)
                || !String.Equals(Path.GetExtension(target), ".exe", StringComparison.OrdinalIgnoreCase))
        {
            throw new IOException("Invalid launcher update destination.");
        }
        string expected = Environment.GetEnvironmentVariable("XENON_UPDATE_SHA");
        string staged = Path.Combine(work, "next.exe");
        string backup = Path.Combine(work, "previous.exe");
        string ready = Path.Combine(work, "ready");
        PayloadFooter.Read(target);
        using (Process previous = Process.GetProcessById(Int32.Parse(Environment.GetEnvironmentVariable("XENON_UPDATE_PARENT"))))
        {
            File.Copy(executable, staged);
            using (SHA256 sha = SHA256.Create())
            using (FileStream input = File.OpenRead(staged))
            {
                string actual = BitConverter.ToString(sha.ComputeHash(input)).Replace("-", "");
                if (!String.Equals(expected, actual, StringComparison.OrdinalIgnoreCase))
                    throw new IOException("Launcher changed before installation.");
            }
            // A full rollback image must be available before we ask the old window to exit.
            File.Copy(target, backup);
            if (!SameFileContents(target, backup)) throw new IOException("Cannot back up installed launcher.");
            using (File.Create(Path.Combine(work, "waiting"))) {}
            if (!previous.WaitForExit(30000)) throw new IOException("Previous launcher is still running.");
        }
        // Keep the installed entry point intact on replacement failure. The
        // previous executable retains the entire payload for cold recovery.
        if (!SameFileContents(target, backup)) throw new IOException("Installed launcher changed during update.");
        Process child = null;
        try
        {
            ReplaceWithRetry(staged, target);
            string launcher = EnsureBundle(target, footer, Path.Combine(directory, BundleDirectoryName));
            child = LaunchLauncher(launcher, new string[] { "--new-instance" }, target, ready);
            Stopwatch timer = Stopwatch.StartNew();
            while (!child.WaitForExit(100) && timer.ElapsedMilliseconds < 120000)
            {
                if (File.Exists(ready)) return;
            }
            throw new IOException("Updated launcher did not confirm startup.");
        }
        catch
        {
            try
            {
                if (child != null && !child.HasExited)
                {
                    child.Kill();
                    child.WaitForExit(10000);
                }
            }
            finally
            {
                if (!File.Exists(target)) File.Move(backup, target);
                else if (!SameFileContents(target, backup)) ReplaceWithRetry(backup, target);
                var restart = new ProcessStartInfo { FileName = target, UseShellExecute = false, WorkingDirectory = directory };
                ClearUpdateEnvironment(restart);
                Process.Start(restart);
            }
            throw;
        }
        finally
        {
            if (child != null) child.Dispose();
        }
    }

    private static bool SameFileContents(string first, string second)
    {
        using (SHA256 sha = SHA256.Create())
        using (FileStream left = File.OpenRead(first))
        using (FileStream right = File.OpenRead(second))
        {
            return left.Length == right.Length &&
                BitConverter.ToString(sha.ComputeHash(left)) == BitConverter.ToString(sha.ComputeHash(right));
        }
    }

    // Windows may hold the executable briefly after its owning process exits.
    private static void ReplaceWithRetry(string source, string target)
    {
        Stopwatch timer = Stopwatch.StartNew();
        while (true)
        {
            try
            {
                File.Replace(source, target, null);
                return;
            }
            catch (IOException)
            {
                if (timer.ElapsedMilliseconds >= 30000 || !File.Exists(source) || !File.Exists(target)) throw;
            }
            catch (UnauthorizedAccessException)
            {
                if (timer.ElapsedMilliseconds >= 30000) throw;
            }
            Thread.Sleep(200);
        }
    }

    private static void ClearUpdateEnvironment(ProcessStartInfo startInfo)
    {
        startInfo.EnvironmentVariables.Remove("XENON_UPDATE_PARENT");
        startInfo.EnvironmentVariables.Remove("XENON_UPDATE_WORK");
        startInfo.EnvironmentVariables.Remove("XENON_UPDATE_SHA");
        startInfo.EnvironmentVariables.Remove("XENON_UPDATE_VERSION");
        startInfo.EnvironmentVariables.Remove("XENON_UPDATE_READY");
    }

    private static Process LaunchLauncher(string launcherPath, string[] arguments, string executable, string ready)
    {
        ProcessStartInfo startInfo = new ProcessStartInfo
        {
            FileName = launcherPath,
            WorkingDirectory = Path.GetDirectoryName(launcherPath),
            UseShellExecute = false,
            Arguments = BuildArgumentString(arguments)
        };

        startInfo.EnvironmentVariables["XENON_BOOTSTRAP_EXE"] = executable;
        ClearUpdateEnvironment(startInfo);
        if (ready != null)
        {
            startInfo.EnvironmentVariables["XENON_UPDATE_READY"] = ready;
            startInfo.EnvironmentVariables["XENON_UPDATE_VERSION"] = Environment.GetEnvironmentVariable("XENON_UPDATE_VERSION");
        }
        Process process = Process.Start(startInfo);
        if (process == null)
        {
            throw new IOException("Failed to start extracted Xenon launcher.");
        }
        return process;
    }

    private static string BuildArgumentString(string[] arguments)
    {
        StringBuilder commandLine = new StringBuilder();
        for (int i = 0; i < arguments.Length; i++)
        {
            if (i > 0)
            {
                commandLine.Append(' ');
            }

            commandLine.Append(QuoteArgument(arguments[i]));
        }

        return commandLine.ToString();
    }

    private static string QuoteArgument(string argument)
    {
        if (string.IsNullOrEmpty(argument))
        {
            return "\"\"";
        }

        bool needsQuotes = false;
        for (int i = 0; i < argument.Length; i++)
        {
            char ch = argument[i];
            if (char.IsWhiteSpace(ch) || ch == '"')
            {
                needsQuotes = true;
                break;
            }
        }

        if (!needsQuotes)
        {
            return argument;
        }

        StringBuilder builder = new StringBuilder();
        builder.Append('"');

        int backslashCount = 0;
        for (int i = 0; i < argument.Length; i++)
        {
            char ch = argument[i];
            if (ch == '\\')
            {
                backslashCount++;
                continue;
            }

            if (ch == '"')
            {
                builder.Append('\\', backslashCount * 2 + 1);
                builder.Append('"');
                backslashCount = 0;
                continue;
            }

            if (backslashCount > 0)
            {
                builder.Append('\\', backslashCount);
                backslashCount = 0;
            }

            builder.Append(ch);
        }

        if (backslashCount > 0)
        {
            builder.Append('\\', backslashCount * 2);
        }

        builder.Append('"');
        return builder.ToString();
    }

    private static void TryDeleteDirectory(string path)
    {
        try
        {
            if (Directory.Exists(path))
            {
                Directory.Delete(path, true);
            }
        }
        catch
        {
        }
    }

    private sealed class PayloadFooter
    {
        private const int HashLength = 32;
        private const int FooterSize = 16 + 8 + HashLength;
        private readonly byte[] payloadHash;

        private PayloadFooter(long payloadOffset, long payloadLength, byte[] payloadHashBytes)
        {
            PayloadOffset = payloadOffset;
            PayloadLength = payloadLength;
            payloadHash = payloadHashBytes;
        }

        public long PayloadOffset { get; private set; }

        public long PayloadLength { get; private set; }

        public string PayloadHashHex
        {
            get
            {
                StringBuilder builder = new StringBuilder(payloadHash.Length * 2);
                for (int i = 0; i < payloadHash.Length; i++)
                {
                    builder.Append(payloadHash[i].ToString("x2"));
                }

                return builder.ToString();
            }
        }

        public static PayloadFooter Read(string executablePath)
        {
            using (FileStream stream = new FileStream(executablePath, FileMode.Open, FileAccess.Read, FileShare.Read))
            {
                if (stream.Length < FooterSize)
                {
                    throw new IOException("Bootstrap executable does not contain an embedded payload footer.");
                }

                stream.Seek(-FooterSize, SeekOrigin.End);
                byte[] footerBytes = new byte[FooterSize];
                ReadExactly(stream, footerBytes, 0, footerBytes.Length);

                string magic = PayloadEncoding.GetString(footerBytes, 0, 16);
                if (!string.Equals(magic, PayloadMagic, StringComparison.Ordinal))
                {
                    throw new IOException("Bootstrap executable payload marker was not found.");
                }

                long payloadLength = BitConverter.ToInt64(footerBytes, 16);
                if (payloadLength <= 0)
                {
                    throw new IOException("Embedded payload length is invalid.");
                }

                long payloadOffset = stream.Length - FooterSize - payloadLength;
                if (payloadOffset < 0)
                {
                    throw new IOException("Embedded payload offset is invalid.");
                }

                byte[] payloadHash = new byte[HashLength];
                Buffer.BlockCopy(footerBytes, 24, payloadHash, 0, HashLength);
                return new PayloadFooter(payloadOffset, payloadLength, payloadHash);
            }
        }

        private static void ReadExactly(Stream stream, byte[] buffer, int offset, int count)
        {
            while (count > 0)
            {
                int read = stream.Read(buffer, offset, count);
                if (read <= 0)
                {
                    throw new EndOfStreamException("Unexpected end of bootstrap executable while reading payload footer.");
                }

                offset += read;
                count -= read;
            }
        }
    }

    private sealed class BoundedStream : Stream
    {
        private readonly Stream baseStream;
        private readonly long start;
        private readonly long length;
        private long position;

        public BoundedStream(Stream baseStream, long start, long length)
        {
            this.baseStream = baseStream;
            this.start = start;
            this.length = length;
            position = 0;
            this.baseStream.Seek(start, SeekOrigin.Begin);
        }

        public override bool CanRead
        {
            get { return true; }
        }

        public override bool CanSeek
        {
            get { return true; }
        }

        public override bool CanWrite
        {
            get { return false; }
        }

        public override long Length
        {
            get { return length; }
        }

        public override long Position
        {
            get { return position; }
            set { Seek(value, SeekOrigin.Begin); }
        }

        public override void Flush()
        {
        }

        public override int Read(byte[] buffer, int offset, int count)
        {
            long remaining = length - position;
            if (remaining <= 0)
            {
                return 0;
            }

            if (count > remaining)
            {
                count = (int)remaining;
            }

            int read = baseStream.Read(buffer, offset, count);
            position += read;
            return read;
        }

        public override long Seek(long offset, SeekOrigin origin)
        {
            long target;
            switch (origin)
            {
                case SeekOrigin.Begin:
                    target = offset;
                    break;
                case SeekOrigin.Current:
                    target = position + offset;
                    break;
                case SeekOrigin.End:
                    target = length + offset;
                    break;
                default:
                    throw new ArgumentOutOfRangeException("origin");
            }

            if (target < 0 || target > length)
            {
                throw new ArgumentOutOfRangeException("offset");
            }

            baseStream.Seek(start + target, SeekOrigin.Begin);
            position = target;
            return position;
        }

        public override void SetLength(long value)
        {
            throw new NotSupportedException();
        }

        public override void Write(byte[] buffer, int offset, int count)
        {
            throw new NotSupportedException();
        }
    }
}

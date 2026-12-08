using System.IO;
using System.IO.Compression;
using System.Text;
using Microsoft.Extensions.Logging;

namespace HomeLine.App.Infrastructure;

public sealed class RollingFileLoggerProvider : ILoggerProvider
{
    private const long MaxFileBytes = 5L * 1024L * 1024L;
    private const int MaxRetainedFiles = 3;
    private const int MaxRecentLines = 200;

    private readonly object _sync = new();
    private readonly Queue<string> _recentLines = new(MaxRecentLines + 1);
    private readonly string _logDir;
    private readonly string _baseFilePath;

    public string LogDirectory => _logDir;

    public RollingFileLoggerProvider(string? logDirectory = null)
    {
        _logDir = logDirectory ?? Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
            "HomeLine",
            "logs");
        Directory.CreateDirectory(_logDir);
        _baseFilePath = Path.Combine(_logDir, "homeline.log");
    }

    public ILogger CreateLogger(string categoryName) => new CategoryLogger(this, categoryName);

    public IReadOnlyList<string> GetRecentLines()
    {
        lock (_sync)
        {
            return _recentLines.ToArray();
        }
    }

    public string ExportLogsZip(string destinationZipPath)
    {
        lock (_sync)
        {
            if (File.Exists(destinationZipPath))
            {
                File.Delete(destinationZipPath);
            }

            using var archive = ZipFile.Open(destinationZipPath, ZipArchiveMode.Create);
            foreach (var file in Directory.GetFiles(_logDir, "homeline*.log"))
            {
                try
                {
                    archive.CreateEntryFromFile(file, Path.GetFileName(file), CompressionLevel.Optimal);
                }
                catch
                {
                    // Skip locked files gracefully
                }
            }

            return destinationZipPath;
        }
    }

    internal void WriteEntry(LogLevel level, string category, string message, Exception? exception)
    {
        var shortLvl = level switch
        {
            LogLevel.Trace => "TRC",
            LogLevel.Debug => "DBG",
            LogLevel.Information => "INF",
            LogLevel.Warning => "WRN",
            LogLevel.Error => "ERR",
            LogLevel.Critical => "CRT",
            _ => "LOG"
        };

        var line = exception is null
            ? $"{DateTime.Now:yyyy-MM-dd HH:mm:ss.fff} [{shortLvl}] [{category}] {message}"
            : $"{DateTime.Now:yyyy-MM-dd HH:mm:ss.fff} [{shortLvl}] [{category}] {message} | {exception}";

        lock (_sync)
        {
            _recentLines.Enqueue(line);
            while (_recentLines.Count > MaxRecentLines)
            {
                _recentLines.Dequeue();
            }

            try
            {
                RotateIfNeededLocked();
                File.AppendAllText(_baseFilePath, line + Environment.NewLine, Encoding.UTF8);
            }
            catch
            {
                // Avoid secondary crash in logger
            }
        }
    }

    private void RotateIfNeededLocked()
    {
        if (!File.Exists(_baseFilePath))
        {
            return;
        }

        var info = new FileInfo(_baseFilePath);
        if (info.Length < MaxFileBytes)
        {
            return;
        }

        for (var i = MaxRetainedFiles - 1; i >= 1; i--)
        {
            var src = i == 1 ? _baseFilePath : Path.Combine(_logDir, $"homeline.{i - 1}.log");
            var dst = Path.Combine(_logDir, $"homeline.{i}.log");
            if (File.Exists(src))
            {
                File.Move(src, dst, overwrite: true);
            }
        }
    }

    public void Dispose()
    {
        // File streams opened per write
    }

    private sealed class CategoryLogger(RollingFileLoggerProvider provider, string category) : ILogger
    {
        public IDisposable? BeginScope<TState>(TState state) where TState : notnull => null;
        public bool IsEnabled(LogLevel logLevel) => logLevel >= LogLevel.Information;

        public void Log<TState>(
            LogLevel logLevel,
            EventId eventId,
            TState state,
            Exception? exception,
            Func<TState, Exception?, string> formatter)
        {
            if (!IsEnabled(logLevel)) return;
            var msg = formatter(state, exception);
            provider.WriteEntry(logLevel, category, msg, exception);
        }
    }
}

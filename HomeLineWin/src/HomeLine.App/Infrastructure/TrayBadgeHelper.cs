using System.Drawing;
using System.Drawing.Drawing2D;
using System.Drawing.Imaging;
using System.IO;
using System.Runtime.InteropServices;
using System.Windows;

namespace HomeLine.App.Infrastructure;

public static partial class TrayBadgeHelper
{
    public static Icon CreateTrayIconWithBadge(int onlineCount, bool isDnd)
    {
        try
        {
            using var baseBmp = LoadBaseLogoBitmap(32) ?? CreateFallbackLogoBitmap(32);
            using var canvas = new Bitmap(32, 32, PixelFormat.Format32bppArgb);
            using (var g = Graphics.FromImage(canvas))
            {
                g.SmoothingMode = SmoothingMode.AntiAlias;
                g.Clear(Color.Transparent);
                g.DrawImage(baseBmp, 0, 0, 32, 32);

                if (isDnd)
                {
                    using var redBrush = new SolidBrush(Color.FromArgb(255, 59, 48));
                    using var borderPen = new Pen(Color.White, 1.5f);
                    g.FillEllipse(redBrush, 18, 1, 13, 13);
                    g.DrawEllipse(borderPen, 18, 1, 13, 13);
                }
                else if (onlineCount > 0)
                {
                    var label = onlineCount > 9 ? "9+" : onlineCount.ToString();
                    using var greenBrush = new SolidBrush(Color.FromArgb(40, 205, 65));
                    using var borderPen = new Pen(Color.White, 1.5f);
                    using var font = new Font("Segoe UI", onlineCount > 9 ? 7f : 8f, System.Drawing.FontStyle.Bold, GraphicsUnit.Point);
                    using var textBrush = new SolidBrush(Color.White);
                    using var sf = new StringFormat { Alignment = StringAlignment.Center, LineAlignment = StringAlignment.Center };
                    var rect = new RectangleF(15, 0, 16, 15);
                    g.FillEllipse(greenBrush, rect);
                    g.DrawEllipse(borderPen, rect);
                    g.DrawString(label, font, textBrush, new RectangleF(15, 1, 16, 14), sf);
                }
            }

            var hIcon = canvas.GetHicon();
            try
            {
                using var temp = Icon.FromHandle(hIcon);
                return (Icon)temp.Clone();
            }
            finally
            {
                DestroyIcon(hIcon);
            }
        }
        catch
        {
            using var fallback = CreateFallbackLogoBitmap(32);
            var hIcon = fallback.GetHicon();
            try
            {
                using var temp = Icon.FromHandle(hIcon);
                return (Icon)temp.Clone();
            }
            finally
            {
                DestroyIcon(hIcon);
            }
        }
    }

    private static Bitmap? LoadBaseLogoBitmap(int size)
    {
        try
        {
            var res = Application.GetResourceStream(new Uri("pack://application:,,,/Assets/HomeLine.ico"));
            if (res?.Stream is null) return null;
            using var icon = new Icon(res.Stream, new System.Drawing.Size(size, size));
            return icon.ToBitmap();
        }
        catch
        {
            return null;
        }
    }

    private static Bitmap CreateFallbackLogoBitmap(int size)
    {
        var bmp = new Bitmap(size, size, PixelFormat.Format32bppArgb);
        using var g = Graphics.FromImage(bmp);
        g.SmoothingMode = SmoothingMode.AntiAlias;
        using var bg = new SolidBrush(Color.FromArgb(20, 20, 22));
        g.FillEllipse(bg, 2, 2, size - 4, size - 4);
        using var fg = new SolidBrush(Color.White);
        g.FillEllipse(fg, size / 3, size / 3, size / 3, size / 3);
        return bmp;
    }

    [LibraryImport("user32.dll")]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static partial bool DestroyIcon(IntPtr handle);
}

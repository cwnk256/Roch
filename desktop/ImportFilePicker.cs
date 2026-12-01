using Microsoft.Win32;

namespace Roch.Desktop;

internal static class ImportFilePicker
{
    internal static Task<string[]> ShowAsync()
    {
        var selection = new TaskCompletionSource<string[]>(TaskCreationOptions.RunContinuationsAsynchronously);
        // Keep the workbench enabled so it can receive drops from the Windows file dialog.
        var thread = new Thread(() =>
        {
            try
            {
                var dialog = new OpenFileDialog
                {
                    Title = "选择要导入的文件",
                    Filter = "支持的文档|*.txt;*.docx;*.pdf;*.xlsx;*.xls",
                    Multiselect = true
                };
                selection.SetResult(dialog.ShowDialog() == true ? dialog.FileNames : []);
            }
            catch (Exception error) { selection.SetException(error); }
        }) { IsBackground = true };
        thread.SetApartmentState(ApartmentState.STA);
        thread.Start();
        return selection.Task;
    }
}

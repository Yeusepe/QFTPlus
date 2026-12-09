using System.Windows;
using System.Windows.Automation;

namespace QFTPlus;

public partial class StudioWindow
{
    bool repairingControllers;

    UIElement ControllerRepairOptions()
    {
        var status = Muted(Loc.Get("ControllerRepairAbout"), live: true);
        Wpf.Ui.Controls.Button repair = null!;
        void Refresh()
        {
            var tracking = busy || session.Running;
            repair.IsEnabled = !repairingControllers && !tracking && !recording && !training;
            if (!repairingControllers && tracking) status.Text = Loc.Get("ControllerRepairStopTracking");
            else if (!repairingControllers && status.Text == Loc.Get("ControllerRepairStopTracking")) status.Text = Loc.Get("ControllerRepairAbout");
        }
        repair = AsyncButton(Loc.Get("RepairControllers"), async () =>
        {
            if (repairingControllers || busy || session.Running) return;
            repairingControllers = true;
            status.Text = Loc.Get("ControllerRepairWorking");
            Refresh(); trackingRefresh?.Invoke();
            try { status.Text = Loc.Get(await ControllerRepair.RunAsync(session, session.Config["adbTarget"]?.GetValue<string>() ?? "")); }
            catch (Exception error) { status.Text = error.Message; }
            finally { repairingControllers = false; Refresh(); trackingRefresh?.Invoke(); }
        });
        AutomationProperties.SetHelpText(repair, Loc.Get("ControllerRepairAbout"));
        trackingRefresh += Refresh;
        Refresh();
        return Card(Heading(Loc.Get("ControllerRepairHeading")), status, repair);
    }
}

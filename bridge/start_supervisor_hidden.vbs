' Hidden launcher for the BJ_LED bridge supervisor.
' Run by the "BJLED Bridge (SignalRGB)" scheduled task via wscript.exe
' so no console window appears at logon. Window style 0 = hidden.
Dim fso, dir, cmd
Set fso = CreateObject("Scripting.FileSystemObject")
dir = fso.GetParentFolderName(WScript.ScriptFullName)
cmd = "powershell.exe -NoProfile -ExecutionPolicy Bypass -File """ & dir & "\start_with_signalrgb.ps1"""
CreateObject("WScript.Shell").Run cmd, 0, False

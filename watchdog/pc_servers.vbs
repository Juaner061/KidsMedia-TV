' Launch KidsMedia-TV PC backend hidden (no console windows).
' Used by the Task Scheduler logon task (install_autostart.ps1).
Set fso = CreateObject("Scripting.FileSystemObject")
dir = fso.GetParentFolderName(WScript.ScriptFullName)
CreateObject("Wscript.Shell").Run """" & fso.BuildPath(dir, "start_servers.bat") & """"", 0, False

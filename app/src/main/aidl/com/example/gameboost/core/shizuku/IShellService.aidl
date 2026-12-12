package com.example.gameboost.core.shizuku;
import com.example.gameboost.core.shizuku.ShellResult;

interface IShellService {
    void destroy() = 16777114;                 // código reservado por Shizuku
    int getUid() = 1;
    // lineContains: si no está vacío, solo se devuelven las líneas que contengan alguna de esas subcadenas
    ShellResult exec(in String[] argv, long timeoutMs, int maxChars, in String[] lineContains) = 2;
    // JSON: [["settings","put","global","k","v"], ...] — se ejecuta si el servicio muere (dead-man)
    void setDeadman(String restoreCommandsJson) = 3;
    void clearDeadman() = 4;
}

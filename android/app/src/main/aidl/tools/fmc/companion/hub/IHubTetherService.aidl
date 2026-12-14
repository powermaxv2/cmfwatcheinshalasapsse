package tools.fmc.companion.hub;

interface IHubTetherService {
    void destroy() = 16777114;
    String startHotspot() = 1;
    String stopHotspot() = 2;
    String readNetSnapshot() = 3;
    String lockScreen() = 4;
    String setDnd(boolean enable) = 5;
    String readSoftApConfig() = 6;
}

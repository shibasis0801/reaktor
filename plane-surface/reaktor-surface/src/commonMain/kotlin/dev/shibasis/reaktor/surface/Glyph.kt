package dev.shibasis.reaktor.surface

data class Glyph(
    val name: String,
    val paths: List<String>,
    val viewport: Float = 24f,
    val strokeWidth: Float = 1.75f,
) {
    constructor(name: String, vararg paths: String) : this(name, paths.toList())
}

object Glyphs {
    val ArrowLeft = Glyph("arrow-left", "M19 12H5", "M12 19L5 12L12 5")
    val ArrowRight = Glyph("arrow-right", "M5 12H19", "M12 5L19 12L12 19")
    val ArrowUp = Glyph("arrow-up", "M12 19V5", "M5 12L12 5L19 12")
    val ArrowDown = Glyph("arrow-down", "M12 5V19", "M19 12L12 19L5 12")
    val ChevronLeft = Glyph("chevron-left", "M15 18L9 12L15 6")
    val ChevronRight = Glyph("chevron-right", "M9 18L15 12L9 6")
    val ChevronUp = Glyph("chevron-up", "M18 15L12 9L6 15")
    val ChevronDown = Glyph("chevron-down", "M6 9L12 15L18 9")
    val Menu = Glyph("menu", "M4 6H20", "M4 12H20", "M4 18H20")
    val Close = Glyph("close", "M18 6L6 18", "M6 6L18 18")
    val ExternalLink = Glyph("external-link", "M15 3H21V9", "M10 14L21 3", "M18 13V19C18 20.1 17.1 21 16 21H5C3.9 21 3 20.1 3 19V8C3 6.9 3.9 6 5 6H11")
    val Home = Glyph("home", "M3 10L12 3L21 10V20C21 20.6 20.6 21 20 21H4C3.4 21 3 20.6 3 20V10Z", "M9 21V12H15V21")

    val Plus = Glyph("plus", "M12 5V19", "M5 12H19")
    val Minus = Glyph("minus", "M5 12H19")
    val Check = Glyph("check", "M20 6L9 17L4 12")
    val Copy = Glyph("copy", "M9 9H20V20H9Z", "M5 15H4C3.4 15 3 14.6 3 14V4C3 3.4 3.4 3 4 3H14C14.6 3 15 3.4 15 4V5")
    val Trash = Glyph("trash", "M3 6H21", "M8 6V4H16V6", "M19 6L18 20C18 20.6 17.6 21 17 21H7C6.4 21 6 20.6 6 20L5 6")
    val Edit = Glyph("edit", "M12 20H21", "M16.5 3.5L20.5 7.5L8 20H4V16L16.5 3.5Z")
    val Refresh = Glyph("refresh", "M21 12A9 9 0 1 1 18.4 5.6", "M21 3V9H15")
    val Search = Glyph("search", "M11 3A8 8 0 1 0 11 19A8 8 0 1 0 11 3Z", "M21 21L16.65 16.65")
    val Filter = Glyph("filter", "M22 3H2L10 12.5V19L14 21V12.5L22 3Z")
    val Share = Glyph("share", "M4 12V20H20V12", "M16 6L12 2L8 6", "M12 2V15")
    val Send = Glyph("send", "M22 2L11 13", "M22 2L15 22L11 13L2 9L22 2Z")
    val Play = Glyph("play", "M6 4L20 12L6 20V4Z")
    val Stop = Glyph("stop", "M6 6H18V18H6Z")
    val Pause = Glyph("pause", "M6 4H10V20H6Z", "M14 4H18V20H14Z")
    val Settings = Glyph("settings", "M12 9A3 3 0 1 0 12 15A3 3 0 1 0 12 9Z", "M12 2V4", "M12 20V22", "M4.9 4.9L6.3 6.3", "M17.7 17.7L19.1 19.1", "M2 12H4", "M20 12H22", "M4.9 19.1L6.3 17.7", "M17.7 6.3L19.1 4.9")
    val Sliders = Glyph("sliders", "M4 21V14", "M4 10V3", "M12 21V12", "M12 8V3", "M20 21V16", "M20 12V3", "M2 14H6", "M10 8H14", "M18 16H22")
    val MoreHorizontal = Glyph("more-horizontal", "M5 12H5.01", "M12 12H12.01", "M19 12H19.01")
    val MoreVertical = Glyph("more-vertical", "M12 5H12.01", "M12 12H12.01", "M12 19H12.01")
    val Pin = Glyph("pin", "M12 17V22", "M9 4H15L14 10L17 13V15H7V13L10 10L9 4Z")
    val Download = Glyph("download", "M21 15V19C21 20.1 20.1 21 19 21H5C3.9 21 3 20.1 3 19V15", "M7 10L12 15L17 10", "M12 15V3")
    val Upload = Glyph("upload", "M21 15V19C21 20.1 20.1 21 19 21H5C3.9 21 3 20.1 3 19V15", "M17 8L12 3L7 8", "M12 3V15")
    val Save = Glyph("save", "M19 21H5C3.9 21 3 20.1 3 19V5C3 3.9 3.9 3 5 3H16L21 8V19C21 20.1 20.1 21 19 21Z", "M17 21V13H7V21", "M7 3V8H15")

    val CheckCircle = Glyph("check-circle", "M12 2A10 10 0 1 0 12 22A10 10 0 1 0 12 2Z", "M9 12L11 14L15 10")
    val AlertCircle = Glyph("alert-circle", "M12 2A10 10 0 1 0 12 22A10 10 0 1 0 12 2Z", "M12 8V12", "M12 16H12.01")
    val AlertTriangle = Glyph("alert-triangle", "M10.3 3.8L1.8 18.5C1.2 19.5 1.9 21 3.1 21H20.9C22.1 21 22.8 19.5 22.2 18.5L13.7 3.8C13.1 2.7 10.9 2.7 10.3 3.8Z", "M12 9V13", "M12 17H12.01")
    val Info = Glyph("info", "M12 2A10 10 0 1 0 12 22A10 10 0 1 0 12 2Z", "M12 16V12", "M12 8H12.01")
    val Clock = Glyph("clock", "M12 2A10 10 0 1 0 12 22A10 10 0 1 0 12 2Z", "M12 6V12L16 14")
    val Shield = Glyph("shield", "M12 2L4 5V11C4 16.5 7.4 20.7 12 22C16.6 20.7 20 16.5 20 11V5L12 2Z")
    val Lock = Glyph("lock", "M5 11H19V21H5Z", "M7 11V7A5 5 0 0 1 17 7V11")
    val Unlock = Glyph("unlock", "M5 11H19V21H5Z", "M7 11V7A5 5 0 0 1 16.5 4.5")
    val Bell = Glyph("bell", "M18 8A6 6 0 0 0 6 8C6 15 3 17 3 17H21C21 17 18 15 18 8Z", "M13.7 21A2 2 0 0 1 10.3 21")
    val Sparkles = Glyph("sparkles", "M12 3L14 9L20 11L14 13L12 19L10 13L4 11L10 9L12 3Z", "M19 3V6", "M17.5 4.5H20.5")
    val Zap = Glyph("zap", "M13 2L3 14H12L11 22L21 10H12L13 2Z")

    val Terminal = Glyph("terminal", "M4 17L10 11L4 5", "M12 19H20")
    val Code = Glyph("code", "M16 18L22 12L16 6", "M8 6L2 12L8 18")
    val GitBranch = Glyph("git-branch", "M6 3V15", "M6 3A3 3 0 1 0 6 9A3 3 0 1 0 6 3Z", "M18 6A3 3 0 1 0 18 12A3 3 0 1 0 18 6Z", "M6 15A3 3 0 1 0 6 21A3 3 0 1 0 6 15Z", "M18 12A9 9 0 0 1 9 18")
    val GitCommit = Glyph("git-commit", "M12 9A3 3 0 1 0 12 15A3 3 0 1 0 12 9Z", "M3 12H9", "M15 12H21")
    val GitMerge = Glyph("git-merge", "M6 3V21", "M18 15A3 3 0 1 0 18 21A3 3 0 1 0 18 15Z", "M6 9C6 13 9 18 15 18")
    val Folder = Glyph("folder", "M3 6C3 4.9 3.9 4 5 4H9L11 7H19C20.1 7 21 7.9 21 9V18C21 19.1 20.1 20 19 20H5C3.9 20 3 19.1 3 18V6Z")
    val File = Glyph("file", "M14 2H6C4.9 2 4 2.9 4 4V20C4 21.1 4.9 22 6 22H18C19.1 22 20 21.1 20 20V8L14 2Z", "M14 2V8H20")
    val Layers = Glyph("layers", "M12 2L2 7L12 12L22 7L12 2Z", "M2 17L12 22L22 17", "M2 12L12 17L22 12")
    val Cpu = Glyph("cpu", "M6 6H18V18H6Z", "M9 9H15V15H9Z", "M9 2V6", "M15 2V6", "M9 18V22", "M15 18V22", "M2 9H6", "M2 15H6", "M18 9H22", "M18 15H22")
    val Server = Glyph("server", "M3 4H21V10H3Z", "M3 14H21V20H3Z", "M7 7H7.01", "M7 17H7.01")
    val Database = Glyph("database", "M12 3C7 3 3 4.8 3 7C3 9.2 7 11 12 11C17 11 21 9.2 21 7C21 4.8 17 3 12 3Z", "M3 7V17C3 19.2 7 21 12 21C17 21 21 19.2 21 17V7", "M3 12C3 14.2 7 16 12 16C17 16 21 14.2 21 12")
    val Cloud = Glyph("cloud", "M18 10H16.7A7 7 0 1 0 7 19H18A4.5 4.5 0 0 0 18 10Z")
    val Wifi = Glyph("wifi", "M5 12.5A10 10 0 0 1 19 12.5", "M8.5 16A5 5 0 0 1 15.5 16", "M12 20H12.01")
    val WifiOff = Glyph("wifi-off", "M2 2L22 22", "M8.5 16A5 5 0 0 1 14.2 15", "M12 20H12.01")
    val Globe = Glyph("globe", "M12 2A10 10 0 1 0 12 22A10 10 0 1 0 12 2Z", "M2 12H22", "M12 2C14.5 5 16 8.3 16 12C16 15.7 14.5 19 12 22C9.5 19 8 15.7 8 12C8 8.3 9.5 5 12 2Z")
    val Activity = Glyph("activity", "M22 12H18L15 21L9 3L6 12H2")
    val ListIcon = Glyph("list", "M8 6H21", "M8 12H21", "M8 18H21", "M3 6H3.01", "M3 12H3.01", "M3 18H3.01")
    val Grid = Glyph("grid", "M3 3H10V10H3Z", "M14 3H21V10H14Z", "M14 14H21V21H14Z", "M3 14H10V21H3Z")

    val Mic = Glyph("mic", "M12 2A3 3 0 0 0 9 5V12A3 3 0 0 0 15 12V5A3 3 0 0 0 12 2Z", "M19 10V12A7 7 0 0 1 5 12V10", "M12 19V22", "M8 22H16")
    val MicOff = Glyph("mic-off", "M2 2L22 22", "M9 9V12A3 3 0 0 0 14.1 14.1", "M15 9.3V5A3 3 0 0 0 9.6 3.2", "M17 16.9A7 7 0 0 1 5 12V10", "M12 19V22", "M8 22H16")
    val Camera = Glyph("camera", "M23 19C23 20.1 22.1 21 21 21H3C1.9 21 1 20.1 1 19V8C1 6.9 1.9 6 3 6H7L9 3H15L17 6H21C22.1 6 23 6.9 23 8V19Z", "M12 9A4 4 0 1 0 12 17A4 4 0 1 0 12 9Z")
    val QrCode = Glyph("qr-code", "M3 3H10V10H3Z", "M14 3H21V10H14Z", "M3 14H10V21H3Z", "M14 14H17V17H14Z", "M18 18H21V21H18Z", "M14 21H17", "M21 14V16")
    val Smartphone = Glyph("smartphone", "M6 2H18V22H6Z", "M12 18H12.01")
    val Laptop = Glyph("laptop", "M4 5H20V16H4Z", "M2 19H22")
    val Sun = Glyph("sun", "M12 8A4 4 0 1 0 12 16A4 4 0 1 0 12 8Z", "M12 2V4", "M12 20V22", "M4.9 4.9L6.3 6.3", "M17.7 17.7L19.1 19.1", "M2 12H4", "M20 12H22", "M4.9 19.1L6.3 17.7", "M17.7 6.3L19.1 4.9")
    val Moon = Glyph("moon", "M21 12.8A9 9 0 1 1 11.2 3A7 7 0 0 0 21 12.8Z")
    val Eye = Glyph("eye", "M2 12C4.5 7 8 5 12 5C16 5 19.5 7 22 12C19.5 17 16 19 12 19C8 19 4.5 17 2 12Z", "M12 9A3 3 0 1 0 12 15A3 3 0 1 0 12 9Z")
    val EyeOff = Glyph("eye-off", "M2 2L22 22", "M6.7 6.7C4.6 8 3 9.8 2 12C4.5 17 8 19 12 19C14.1 19 16 18.4 17.7 17.3", "M10.6 5.2C11.1 5.1 11.5 5 12 5C16 5 19.5 7 22 12C21.3 13.4 20.4 14.6 19.4 15.6")
    val Message = Glyph("message", "M21 15C21 16.1 20.1 17 19 17H7L3 21V5C3 3.9 3.9 3 5 3H19C20.1 3 21 3.9 21 5V15Z")
    val User = Glyph("user", "M12 4A4 4 0 1 0 12 12A4 4 0 1 0 12 4Z", "M4 21V19C4 16.8 5.8 15 8 15H16C18.2 15 20 16.8 20 19V21")
    val Users = Glyph("users", "M9 4A4 4 0 1 0 9 12A4 4 0 1 0 9 4Z", "M2 21V19C2 16.8 3.8 15 6 15H12C14.2 15 16 16.8 16 19V21", "M16 4.5A3.5 3.5 0 0 1 16 11.5", "M22 21V19C22 17.2 20.8 15.6 19 15.1")
    val UserPlus = Glyph("user-plus", "M10 4A4 4 0 1 0 10 12A4 4 0 1 0 10 4Z", "M2 21V19C2 16.8 3.8 15 6 15H14C16.2 15 18 16.8 18 19V21", "M19 8V14", "M16 11H22")
    val Key = Glyph("key", "M8 11A4 4 0 1 0 8 19A4 4 0 1 0 8 11Z", "M11.3 12.7L21 3", "M18 6L21 9", "M15 9L17 11")

    val BarChart = Glyph("bar-chart", "M12 20V10", "M18 20V4", "M6 20V16")
    val Ban = Glyph("ban", "M12 2A10 10 0 1 0 12 22A10 10 0 1 0 12 2Z", "M4.93 4.93L19.07 19.07")
    val Calendar = Glyph("calendar", "M3 6C3 4.9 3.9 4 5 4H19C20.1 4 21 4.9 21 6V20C21 21.1 20.1 22 19 22H5C3.9 22 3 21.1 3 20V6Z", "M16 2V6", "M8 2V6", "M3 10H21")
    val SwitchCamera = Glyph("switch-camera", "M11 19H4C2.9 19 2 18.1 2 17V8C2 6.9 2.9 6 4 6H7L9 3H15L17 6H20C21.1 6 22 6.9 22 8V17C22 18.1 21.1 19 20 19H13", "M12 9A3.5 3.5 0 1 0 12 16A3.5 3.5 0 1 0 12 9Z", "M15 21L13 19L15 17", "M9 17L11 19L9 21")
    val CheckSquare = Glyph("check-square", "M9 11L12 14L22 4", "M21 12V19C21 20.1 20.1 21 19 21H5C3.9 21 3 20.1 3 19V5C3 3.9 3.9 3 5 3H16")
    val CheckCheck = Glyph("check-check", "M18 6L7 17L2 12", "M22 10L14.5 17.5L13 16")
    val Leaf = Glyph("leaf", "M11 20A7 7 0 0 1 9.8 6.1C15.5 5 17 4.48 19 2C20 4 21 6.18 21 10C21 15.5 16.5 20 11 20Z", "M2 21C2 18 3.85 15.64 7.08 15C9.5 14.52 12 13 13 12")
    val Smile = Glyph("smile", "M12 2A10 10 0 1 0 12 22A10 10 0 1 0 12 2Z", "M8 14C8.9 15.2 10.4 16 12 16C13.6 16 15.1 15.2 16 14", "M9 9H9.01", "M15 9H15.01")
    val Trophy = Glyph("trophy", "M6 9H4.5C3.1 9 2 7.9 2 6.5C2 5.1 3.1 4 4.5 4H6", "M18 9H19.5C20.9 9 22 7.9 22 6.5C22 5.1 20.9 4 19.5 4H18", "M4 22H20", "M10 14.66V17C10 17.55 9.53 17.98 9.03 18.21C7.85 18.75 7 20.24 7 22", "M14 14.66V17C14 17.55 14.47 17.98 14.97 18.21C16.15 18.75 17 20.24 17 22", "M18 2H6V9C6 12.31 8.69 15 12 15C15.31 15 18 12.31 18 9V2Z")
    val Compass = Glyph("compass", "M12 2A10 10 0 1 0 12 22A10 10 0 1 0 12 2Z", "M16.24 7.76L14.12 14.12L7.76 16.24L9.88 9.88L16.24 7.76Z")
    val Dumbbell = Glyph("dumbbell", "M6.5 6.5L17.5 17.5", "M21 21L20 20", "M3 3L4 4", "M18 22L22 18", "M2 6L6 2", "M3 10L10 3", "M14 21L21 14")
    val Messages = Glyph("messages", "M14 9A2 2 0 0 1 12 11H6L2 15V4C2 2.9 2.9 2 4 2H12C13.1 2 14 2.9 14 4V9Z", "M18 9H20C21.1 9 22 9.9 22 11V22L18 18H12C10.9 18 10 17.1 10 16V15")
    val Headphones = Glyph("headphones", "M3 14H6A2 2 0 0 1 8 16V19A2 2 0 0 1 6 21H5A2 2 0 0 1 3 19V12A9 9 0 0 1 21 12V19A2 2 0 0 1 19 21H18A2 2 0 0 1 16 19V16A2 2 0 0 1 18 14H21")
    val HelpCircle = Glyph("help-circle", "M12 2A10 10 0 1 0 12 22A10 10 0 1 0 12 2Z", "M9.09 9A3 3 0 0 1 14.92 10C14.92 12 12 13 12 13", "M12 17H12.01")
    val Keyboard = Glyph("keyboard", "M2 6C2 4.9 2.9 4 4 4H20C21.1 4 22 4.9 22 6V18C22 19.1 21.1 20 20 20H4C2.9 20 2 19.1 2 18V6Z", "M6 8H6.01", "M10 8H10.01", "M14 8H14.01", "M18 8H18.01", "M8 12H8.01", "M12 12H12.01", "M16 12H16.01", "M7 16H17")
    val Flame = Glyph("flame", "M12 2C12 2 17 6.5 17 12C17 15.87 14.76 19 12 21C9.24 19 7 15.87 7 12C7 9.5 8.5 7 9.5 5.5C9.5 8 11 9 11 9C11 6.5 12 2 12 2Z")
    val BellOff = Glyph("bell-off", "M2 2L22 22", "M8.7 3A6 6 0 0 1 18 8C18 10.6 18.6 12.6 19.2 14", "M6.3 6.3C6.1 6.8 6 7.4 6 8C6 15 3 17 3 17H17", "M13.7 21A2 2 0 0 1 10.3 21")
    val Image = Glyph("image", "M3 5C3 3.9 3.9 3 5 3H19C20.1 3 21 3.9 21 5V19C21 20.1 20.1 21 19 21H5C3.9 21 3 20.1 3 19V5Z", "M9 7A2 2 0 1 0 9 11A2 2 0 1 0 9 7Z", "M21 15L16 10L5 21")
    val Video = Glyph("video", "M2 7C2 5.9 2.9 5 4 5H14C15.1 5 16 5.9 16 7V17C16 18.1 15.1 19 14 19H4C2.9 19 2 18.1 2 17V7Z", "M16 10L22 7V17L16 14V10Z")

    val All: List<Glyph> = listOf(
        ArrowLeft, ArrowRight, ArrowUp, ArrowDown, ChevronLeft, ChevronRight, ChevronUp, ChevronDown,
        Menu, Close, ExternalLink, Home,
        Plus, Minus, Check, Copy, Trash, Edit, Refresh, Search, Filter, Share, Send, Play, Stop, Pause,
        Settings, Sliders, MoreHorizontal, MoreVertical, Pin, Download, Upload, Save,
        CheckCircle, AlertCircle, AlertTriangle, Info, Clock, Shield, Lock, Unlock, Bell, BellOff, Sparkles, Zap,
        Terminal, Code, GitBranch, GitCommit, GitMerge, Folder, File, Layers, Cpu, Server, Database,
        Cloud, Wifi, WifiOff, Globe, Activity, ListIcon, Grid,
        Mic, MicOff, Camera, SwitchCamera, QrCode, Smartphone, Laptop, Sun, Moon, Eye, EyeOff,
        Message, Messages, User, Users, UserPlus, Key,
        BarChart, Ban, Calendar, CheckSquare, CheckCheck, Leaf, Smile, Trophy, Compass, Dumbbell,
        Headphones, HelpCircle, Keyboard, Flame, Image, Video,
    )
}

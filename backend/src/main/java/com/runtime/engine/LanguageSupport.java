package com.runtime.engine;

import java.io.File;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.runtime.model.ApiResponse;
import com.runtime.model.ExecutionResult;

public final class LanguageSupport
{
    public static final int EXECUTION_TIMEOUT_SECONDS = 10;
    public static final long MEMORY_LIMIT_BYTES = 128 * 1024 * 1024L;
    public static final long PIDS_LIMIT = 50L;
    public static final int MAX_OUTPUT_CHARS = 1024 * 1024;

    private static final List<Pattern> BLOCKED_PATTERNS = List.of(
            Pattern.compile("rm\\s+-rf", Pattern.CASE_INSENSITIVE),
            Pattern.compile(":\\(\\)\\{.*\\}", Pattern.CASE_INSENSITIVE),
            Pattern.compile("mkfs", Pattern.CASE_INSENSITIVE),
            Pattern.compile("dd\\s+if=", Pattern.CASE_INSENSITIVE),
            Pattern.compile("curl\\s+", Pattern.CASE_INSENSITIVE),
            Pattern.compile("wget\\s+", Pattern.CASE_INSENSITIVE),
            Pattern.compile("/etc/passwd", Pattern.CASE_INSENSITIVE),
            Pattern.compile("chmod\\s+777", Pattern.CASE_INSENSITIVE),
            Pattern.compile("sudo", Pattern.CASE_INSENSITIVE)
    );

    private static final String JAVA_RUN_FLAGS =
            "-XX:TieredStopAtLevel=1 -XX:+UseSerialGC -Xshare:auto -XX:MaxRAMPercentage=60 -Xss512k";

    private static final Pattern FIRST_TOP_LEVEL_TYPE =
            Pattern.compile("(?m)^(?:public\\s+|final\\s+|abstract\\s+)*(?:class|interface|enum|record)\\s+(\\w+)");

    private LanguageSupport()
    {
    }

    public static ApiResponse<ExecutionResult> checkSecurity(String code)
    {
        for (Pattern pattern : BLOCKED_PATTERNS) {
            if (pattern.matcher(code).find()) {
                return ApiResponse.error("Code contains blocked content: potentially dangerous operation detected");
            }
        }
        return null;
    }

    public static String extractJavaClassName(String code)
    {
        Pattern pattern = Pattern.compile("public\\s+class\\s+(\\w+)");
        Matcher matcher = pattern.matcher(code);
        if (matcher.find()) {
            return matcher.group(1);
        }
        return "Main";
    }

    public static String getFileName(String language, String code)
    {
        return switch (language.toLowerCase()) {
            case "java"       -> extractJavaClassName(code) + ".java";
            case "python"     -> "main.py";
            case "c"          -> "main.c";
            case "cpp"        -> "main.cpp";
            case "js", "javascript" -> "main.js";
            default -> throw new IllegalArgumentException("Unsupported language: " + language);
        };
    }

    public static String getRunnerKey(String language)
    {
        return switch (language.toLowerCase()) {
            case "java"             -> "java";
            case "python"           -> "python";
            case "c", "cpp"         -> "gcc";
            case "js", "javascript" -> "node";
            default -> throw new IllegalArgumentException("Unsupported language: " + language);
        };
    }

    private static String javaCommand(String code, String className, String extraJvmFlags)
    {
        String flags = extraJvmFlags.isEmpty() ? JAVA_RUN_FLAGS : JAVA_RUN_FLAGS + " " + extraJvmFlags;
        Matcher first = FIRST_TOP_LEVEL_TYPE.matcher(code);
        if (first.find() && first.group(1).equals(className)) {
            return "java " + flags + " " + className + ".java";
        }
        String javacFlags = extraJvmFlags.isEmpty() ? "" : "-J" + extraJvmFlags.replace(" ", " -J") + " ";
        return "javac " + javacFlags + className + ".java && java " + flags + " " + className;
    }

    public static String[] getRunCommand(String language, String code, String stdin, String extraJvmFlags)
    {
        boolean hasInput = stdin != null && !stdin.isEmpty();
        String inputRedirect = hasInput ? " < input.txt" : "";

        return switch (language.toLowerCase()) {
            case "java" -> {
                String className = extractJavaClassName(code);
                yield new String[]{"sh", "-c", javaCommand(code, className, extraJvmFlags) + inputRedirect};
            }
            case "python"           -> new String[]{"sh", "-c", "python main.py" + inputRedirect};
            case "c"                -> new String[]{"sh", "-c", "gcc main.c -o main && ./main" + inputRedirect};
            case "cpp"              -> new String[]{"sh", "-c", "g++ main.cpp -o main && ./main" + inputRedirect};
            case "js", "javascript" -> new String[]{"sh", "-c", "node main.js" + inputRedirect};
            default -> throw new IllegalArgumentException("Unsupported language: " + language);
        };
    }

    public static String[] getRunCommandInteractive(String language, String code, String extraJvmFlags)
    {
        return switch (language.toLowerCase()) {
            case "java" -> {
                String className = extractJavaClassName(code);
                yield new String[]{"sh", "-c", javaCommand(code, className, extraJvmFlags)};
            }
            case "python" -> new String[]{"sh", "-c", "python -u main.py"};
            case "c"      -> new String[]{"sh", "-c", "gcc main.c -o main && stdbuf -o0 -e0 ./main"};
            case "cpp"    -> new String[]{"sh", "-c", "g++ main.cpp -o main && stdbuf -o0 -e0 ./main"};
            case "js", "javascript" -> new String[]{"sh", "-c", "node main.js"};
            default -> throw new IllegalArgumentException("Unsupported language: " + language);
        };
    }

    public static String classifyError(int exitCode, String stdoutStr, String stderrStr)
    {
        if (exitCode == 0)
        {
            return "NONE";
        }
        if (stderrStr.contains("error:") || stderrStr.contains("SyntaxError") || stderrStr.contains("cannot find symbol") || stderrStr.contains("reached end of file"))
        {
            return "COMPILE_ERROR";
        }
        if (stderrStr.contains("EOFError") || stderrStr.contains("NoSuchElementException") || stderrStr.contains("end of file") || (stderrStr.isEmpty() && stdoutStr.isEmpty()))
        {
            return "STDIN_REQUIRED";
        }
        if (stderrStr.contains("Exception") || stderrStr.contains("Traceback") || stderrStr.contains("Error:"))
        {
            return "RUNTIME_ERROR";
        }
        return "UNKNOWN_ERROR";
    }

    public static void deleteDirectory(File dir)
    {
        File[] files = dir.listFiles();
        if (files != null) {
            for (File f : files) f.delete();
        }
        dir.delete();
    }
}

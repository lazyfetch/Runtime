package com.runtime.engine;

import java.io.IOException;
import java.util.function.Consumer;

import com.runtime.model.ApiResponse;
import com.runtime.model.ExecutionResult;
import com.runtime.model.InteractiveSession;

public interface CodeExecutor
{
    ApiResponse<ExecutionResult> execute(String code, String language, String stdin);

    InteractiveSession executeInteractive(String code, String language, Consumer<byte[]> onOutput) throws IOException;

    void terminate(InteractiveSession session);
}

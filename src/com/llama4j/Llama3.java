///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 21+
//PREVIEW
//COMPILE_OPTIONS --add-modules=jdk.incubator.vector
//RUNTIME_OPTIONS --add-modules=jdk.incubator.vector -Djdk.incubator.vector.VECTOR_ACCESS_OOB_CHECK=0
//MAIN com.llama4j.Llama3

// Practical Llama 3 (and 3.1) inference in a single Java file
// Author: Alfonso² Peterssen
// Based on Andrej Karpathy's llama2.c and minbpe projects
//
// Supports llama.cpp's GGUF format, restricted to Q4_0 and Q8_0 quantized models
// Multi-threaded matrix vector multiplication routines implemented using Java's Vector API
// Simple CLI with --chat and --instruct mode
//
// To run just:
// jbang Llama3.java --help
//
// Enjoy!

package com.llama4j;

import VisualLogic.ExternalIF;
import VisualLogic.variables.VSString;
import tools.JVSMain;

import java.awt.Image;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Path;
import java.nio.file.Paths;

import java.util.*;
import java.util.random.RandomGenerator;
import java.util.random.RandomGeneratorFactory;
        
public class Llama3 extends JVSMain {
    // Batch-size used in prompt evaluation.
    private static final int BATCH_SIZE = Integer.getInteger("llama.BatchSize", 16);
    private Image image;
    private VSString in;
    private final VSString out = new VSString();
    
    static iSampler selectSampler(int vocabularySize, float temperature, float topp, int topK, float repetitionPenalty, long rngSeed) {
        iSampler sampler;
        if (temperature == 0.0f) {
            // greedy argmax sampling: take the token with the highest probability
            sampler = iSampler.ARGMAX;
        } else {
            // we sample from this distribution to get the next token
            RandomGenerator rng = RandomGeneratorFactory.getDefault().create(rngSeed);
            // track generated tokens so we can apply repetition penalty
            List<Integer> generated = new ArrayList<>();
            iSampler innerSampler;
            if (topp <= 0 || topp >= 1) {
                // simply sample from the predicted probability distribution
                innerSampler = new CategoricalSampler(rng);
            } else {
                // top-p (nucleus) sampling, clamping the least likely tokens to zero
                innerSampler = new ToppSampler(vocabularySize, topp, rng);
            }
            sampler = logits -> {
                // repetition penalty on logits (before temperature / softmax)
                if (repetitionPenalty != 1.0f && !generated.isEmpty()) {
                    for (int t : generated) {
                        if (t >= 0 && t < logits.size()) {
                            float v = logits.getFloat(t);
                            logits.setFloat(t, v > 0.0f ? v / repetitionPenalty : v * repetitionPenalty);
                        }
                    }
                }
                // top-k filtering on logits (before temperature / softmax)
                if (topK > 0 && topK < logits.size()) {
                    Integer[] idx = new Integer[logits.size()];
                    for (int i = 0; i < idx.length; i++) {
                        idx[i] = i;
                    }
                    Arrays.sort(idx, Comparator.comparingDouble((Integer i) -> logits.getFloat(i)).reversed());
                    float threshold = logits.getFloat(idx[topK - 1]);
                    for (int i = 0; i < logits.size(); i++) {
                        if (logits.getFloat(i) < threshold) {
                            logits.setFloat(i, Float.NEGATIVE_INFINITY);
                        }
                    }
                }
                // apply the temperature to the logits
                logits.divideInPlace(0, logits.size(), temperature);
                // apply softmax to the logits to get the probabilities for next token
                logits.softmaxInPlace(0, logits.size());
                int token = innerSampler.sampleToken(logits);
                generated.add(token);
                return token;
            };
        }
        return sampler;
    }

    static void runInteractive(Llama model, iSampler sampler, Options options) {
        Llama.State state = null;
        List<Integer> conversationTokens = new ArrayList<>();
        ChatFormat chatFormat = new ChatFormat(model.tokenizer());
        conversationTokens.add(chatFormat.beginOfText);
        if (options.systemPrompt() != null) {
            conversationTokens.addAll(chatFormat.encodeMessage(new ChatFormat.Message(ChatFormat.Role.SYSTEM, options.systemPrompt())));
        }
        int startPosition = 0;
        Scanner in = new Scanner(System.in);
        loop: while (true) {
            System.out.print("> ");
            System.out.flush();
            String userText = in.nextLine();
            switch (userText) {
                case "/quit":
                case "/exit": break loop;
                case "/context": {
                    System.out.printf("%d out of %d context tokens used (%d tokens remaining)%n",
                            conversationTokens.size(),
                            options.maxTokens(),
                            options.maxTokens() - conversationTokens.size());
                    continue;
                }
            }
            if (state == null) {
                state = model.createNewState(BATCH_SIZE);
            }
            conversationTokens.addAll(chatFormat.encodeMessage(new ChatFormat.Message(ChatFormat.Role.USER, userText)));
            conversationTokens.addAll(chatFormat.encodeHeader(new ChatFormat.Message(ChatFormat.Role.ASSISTANT, "")));
            Set<Integer> stopTokens = chatFormat.getStopTokens();
            List<Integer> responseTokens = Llama.generateTokens(model, state, startPosition, conversationTokens.subList(startPosition, conversationTokens.size()), stopTokens, options.maxTokens(), sampler, options.echo(), token -> {
                if (options.stream()) {
                    if (!model.tokenizer().isSpecialToken(token)) {
                        System.out.print(model.tokenizer().decode(List.of(token)));
                    }
                }
            });
            // Include stop token in the prompt history, but not in the response displayed to the user.
            conversationTokens.addAll(responseTokens);
            startPosition = conversationTokens.size();
            Integer stopToken = null;
            if (!responseTokens.isEmpty() && stopTokens.contains(responseTokens.getLast())) {
                stopToken = responseTokens.getLast();
                responseTokens.removeLast();
            }
            if (!options.stream()) {
                String responseText = model.tokenizer().decode(responseTokens);
                System.out.println(responseText);
            }
            if (stopToken == null) {
                System.err.println("Ran out of context length...");
                break;
            }
        }
    }

    static String runInstructOnce(Llama model, iSampler sampler, Options options) {
        Llama.State state = model.createNewState(BATCH_SIZE);

        List<Integer> promptTokens = new ArrayList<>();
        Set<Integer> stopTokens;
        try {
            ChatFormat chatFormat = new ChatFormat(model.tokenizer());
            promptTokens.add(chatFormat.beginOfText);
            if (options.systemPrompt() != null) {
                promptTokens.addAll(chatFormat.encodeMessage(new ChatFormat.Message(ChatFormat.Role.SYSTEM, options.systemPrompt())));
            }
            promptTokens.addAll(chatFormat.encodeMessage(new ChatFormat.Message(ChatFormat.Role.USER, options.prompt())));
            promptTokens.addAll(chatFormat.encodeHeader(new ChatFormat.Message(ChatFormat.Role.ASSISTANT, "")));
            stopTokens = chatFormat.getStopTokens();
        } catch (RuntimeException e) {
            // Fallback for non-Llama3-chat models (e.g. Llama 2 / tiny GGUF): plain completion.
            Integer bos = model.tokenizer().getSpecialTokens().get("<s>");
            if (bos == null) {
                bos = model.tokenizer().getSpecialTokens().get("<|begin_of_text|>");
            }
            if (bos != null) {
                promptTokens.add(bos);
            }
            promptTokens.addAll(model.tokenizer().encodeAsList(options.prompt()));
            Integer eos = model.tokenizer().getSpecialTokens().get("</s>");
            if (eos == null) {
                eos = model.tokenizer().getSpecialTokens().get("<|end_of_text|>");
            }
            stopTokens = eos != null ? Set.of(eos) : Set.of();
        }

        List<Integer> responseTokens = Llama.generateTokens(model, state, 0, promptTokens, stopTokens, options.maxTokens(), sampler, options.echo(), token -> {
            if (options.stream()) {
                if (!model.tokenizer().isSpecialToken(token)) {
                    System.out.print(model.tokenizer().decode(List.of(token)));
                    System.out.flush();
                }
            }
        });
        if (!responseTokens.isEmpty() && stopTokens.contains(responseTokens.getLast())) {
            responseTokens.removeLast();
        }
        String responseText = model.tokenizer().decode(responseTokens);
        if (options.stream()) {
            System.out.println();
        } else {
            System.out.println(responseText);
        }
        //printTokens(model, responseTokens);
        return responseText;
    }

    /** Prints each generated token as: index: id 'text'. */
    static void printTokens(Llama model, List<Integer> tokens) {
        System.out.println("tokens (" + tokens.size() + "):");
        for (int i = 0; i < tokens.size(); i++) {
            int id = tokens.get(i);
            String text = Tokenizer.replaceControlCharacters(model.tokenizer().decode(List.of(id)));
            System.out.printf("%4d: %6d '%s'%n", i, id, text);
        }
    }

    record Options(Path modelPath, String prompt, String systemPrompt, boolean interactive,
                   float temperature, float topp, int topK, float repetitionPenalty, long seed, int maxTokens, boolean stream, boolean echo) {

        static final int DEFAULT_MAX_TOKENS = 512;

        Options {
            require(modelPath != null, "Missing argument: --model <path> is required");
            require(interactive || prompt != null, "Missing argument: --prompt is required in --instruct mode e.g. --prompt \"Why is the sky blue?\"");
            require(0 <= temperature, "Invalid argument: --temperature must be non-negative");
            require(0 <= topp && topp <= 1, "Invalid argument: --top-p must be within [0, 1]");
            require(topK >= 0, "Invalid argument: --top-k must be non-negative");
            require(repetitionPenalty > 0, "Invalid argument: --repetition-penalty must be positive");
        }

        static void require(boolean condition, String messageFormat, Object... args) {
            if (!condition) {
                System.out.println("ERROR " + messageFormat.formatted(args));
                System.out.println();
                printUsage(System.out);
                System.exit(-1);
            }
        }

        static void printUsage(PrintStream out) {
            out.println("Usage:  jbang Llama3.java [options]");
            out.println();
            out.println("Options:");
            out.println("  --model, -m <path>            required, path to .gguf file");
            out.println("  --interactive, --chat, -i     run in chat mode");
            out.println("  --instruct                    run in instruct (once) mode, default mode");
            out.println("  --prompt, -p <string>         input prompt");
            out.println("  --system-prompt, -sp <string> (optional) system prompt");
            out.println("  --temperature, -temp <float>  temperature in [0,inf], default 0.8");
            out.println("  --top-p <float>               p value in top-p (nucleus) sampling in [0,1] default 0.95");
            out.println("  --top-k <int>                 k value in top-k sampling, 0 = off, default 50");
            out.println("  --repetition-penalty <float>  penalty for repeated tokens, 1.0 = off, default 1.1");
            out.println("  --seed <long>                 random seed, default System.nanoTime()");
            out.println("  --max-tokens, -n <int>        number of steps to run for < 0 = limited by context length, default " + DEFAULT_MAX_TOKENS);
            out.println("  --stream <boolean>            print tokens during generation; may cause encoding artifacts for non ASCII text, default true");
            out.println("  --echo <boolean>              print ALL tokens to stderr, if true, recommended to set --stream=false, default false");
            out.println();
            out.println("Examples:");
            out.println("  jbang Llama3.java --model llama3.2-1b-q4_0.gguf --prompt \"Tell me a joke\"");
            out.println("  jbang Llama3.java --model llama3.2-1b-q4_0.gguf --system-prompt \"Reply concisely, in French\" --prompt \"Who was Marie Curie?\"");
            out.println("  jbang Llama3.java --model llama3.2-1b-q4_0.gguf --system-prompt \"Answer concisely\" --chat");
            out.println("  jbang Llama3.java --model llama3.2-1b-q4_0.gguf --chat");
            out.println("  jbang Llama3.java --model llama3.2-1b-q4_0.gguf --prompt \"Print 5 emojis\" --stream=false");
        }

        static Options parseOptions(String[] args) {
            String prompt = null;
            String systemPrompt = null;
            float temperature = 0.8f;
            float topp = 0.95f;
            int topK = 50;
            float repetitionPenalty = 1.1f;
            Path modelPath = null;
            long seed = System.nanoTime();
            // Keep max context length small for low-memory devices.
            int maxTokens = DEFAULT_MAX_TOKENS;
            boolean interactive = false;
            boolean stream = true;
            boolean echo = false;

            for (int i = 0; i < args.length; i++) {
                String optionName = args[i];
                require(optionName.startsWith("-"), "Invalid option %s", optionName);
                switch (optionName) {
                    case "--interactive", "--chat", "-i" -> interactive = true;
                    case "--instruct" -> interactive = false;
                    case "--help", "-h" -> {
                        printUsage(System.out);
                        System.exit(0);
                    }
                    default -> {
                        String nextArg;
                        if (optionName.contains("=")) {
                            String[] parts = optionName.split("=", 2);
                            optionName = parts[0];
                            nextArg = parts[1];
                        } else {
                            require(i + 1 < args.length, "Missing argument for option %s", optionName);
                            nextArg = args[i + 1];
                            i += 1; // skip arg
                        }
                        switch (optionName) {
                            case "--prompt", "-p" -> prompt = nextArg;
                            case "--system-prompt", "-sp" -> systemPrompt = nextArg;
                            case "--temperature", "--temp" -> temperature = Float.parseFloat(nextArg);
                            case "--top-p" -> topp = Float.parseFloat(nextArg);
                            case "--top-k" -> topK = Integer.parseInt(nextArg);
                            case "--repetition-penalty" -> repetitionPenalty = Float.parseFloat(nextArg);
                            case "--model", "-m" -> modelPath = Paths.get(nextArg);
                            case "--seed", "-s" -> seed = Long.parseLong(nextArg);
                            case "--max-tokens", "-n" -> maxTokens = Integer.parseInt(nextArg);
                            case "--stream" -> stream = Boolean.parseBoolean(nextArg);
                            case "--echo" -> echo = Boolean.parseBoolean(nextArg);
                            default -> require(false, "Unknown option: %s", optionName);
                        }
                    }
                }
            }
            return new Options(modelPath, prompt, systemPrompt, interactive, temperature, topp, topK, repetitionPenalty, seed, maxTokens, stream, echo);
        }
    }
    
    @Override
    public void init() {
        initPins(0, 1, 0, 1);
        setSize(40, 25);
        element.jSetInnerBorderVisibility(false);
        element.jSetTopPinsVisible(false);
        element.jSetBottomPinsVisible(false);

        image = element.jLoadImage(element.jGetSourcePath() + "icon.gif");

        setPin(0, ExternalIF.C_STRING, ExternalIF.PIN_OUTPUT);
        setPin(1, ExternalIF.C_STRING, ExternalIF.PIN_INPUT);
        element.jSetPinDescription(0, "Out");
        element.jSetPinDescription(1, "In");

        setName("Str->Str");
    }
    
    @Override
    public void initInputPins(){
        in = (VSString)element.getPinInputReference(1);
    }

    @Override
    public void initOutputPins(){
        element.setPinOutputReference(0, out);
    }
  
    @Override
    public void process() {
        try {
            //if(in != null){
                Options options = Options.parseOptions(new String[]{
                    //"--model", "/Users/xuyi/.ollama/models/blobs/sha256-74701a8c35f6c8d9a4b91f3f3497643001d63e0c7a84e085bed452548fa88d45",
                    "--model", "/Users/xuyi/.ollama/models/blobs/sha256-0f62bedb9edb76e05ee6c601a860178c5363cae89c69e9e1c9bccdc1b7b55834",
                    "--prompt", "tell me a joke",//in.getValue(),
                    "--stream", "true",
                });
                Llama model = AOT.tryUsePreLoaded(options.modelPath(), options.maxTokens());
                if (model == null) {
                    // No compatible preloaded model found, fallback to fully parse and load the specified file.
                    model = ModelLoader.loadModel(options.modelPath(), options.maxTokens(), true);
                }
                iSampler sampler = selectSampler(model.configuration().vocabularySize, options.temperature(), options.topp(), options.topK(), options.repetitionPenalty(), options.seed());
                if (options.interactive()) {
                    runInteractive(model, sampler, options);
                } else {
                    runInstructOnce(model, sampler, options); // prints the response itself
                    //out.setValue(runInstructOnce(model, sampler, options));
                    out.setChanged(true);
                    //element.notifyPin(0);
                }
            //}
        } catch (IOException ex) {
            System.getLogger(Llama3.class.getName()).log(System.Logger.Level.ERROR, (String) null, ex);
        }
    }
}

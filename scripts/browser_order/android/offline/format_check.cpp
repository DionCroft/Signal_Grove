// Post-run positive control. This executable is separate from JNI and loads vocabularies only.
#include "local_chat_output.h"
#include "llama-grammar.h"
#include <fstream>
#include <iostream>
#include <memory>

namespace {
bool accepts(const std::string & rule, const std::string & text) {
    std::unique_ptr<llama_grammar, decltype(&llama_grammar_free_impl)> grammar(
        llama_grammar_init_impl(nullptr, rule.c_str(), "root", false, nullptr, 0, nullptr, 0),
        llama_grammar_free_impl);
    if (!grammar) throw std::runtime_error("grammar");
    const auto & stacks = llama_grammar_get_stacks(grammar.get());
    for (unsigned char c : text) {
        if (c >= 128) return false;  // The fixed public examples are ASCII.
        llama_grammar_accept(grammar.get(), c);
        if (stacks.empty()) return false;
    }
    return std::any_of(stacks.begin(), stacks.end(), [](const auto & stack) { return stack.empty(); });
}

void check(const std::string & name, const std::string & schema) {
    auto params = llama_model_default_params();
    params.vocab_only = true;
    std::unique_ptr<llama_model, decltype(&llama_model_free)> model(
        llama_model_load_from_file((name + ".gguf").c_str(), params), llama_model_free);
    if (!model) throw std::runtime_error("vocabulary");
    const auto * vocab = llama_model_get_vocab(model.get());
    auto templates = common_chat_templates_init(model.get(), "");
    if (!templates || !common_chat_templates_was_explicit(templates.get())) throw std::runtime_error("template");
    auto inputs = signal_grove::local_chat_inputs();
    inputs.json_schema = schema;
    common_chat_msg message;
    message.role = "user";
    message.content = "Check the public output shape.";
    inputs.messages.push_back(message);
    common_chat_session session(templates.get(), vocab, inputs);
    common_params_sampling sampling;
    signal_grove::apply_local_chat_sampling(session, vocab, sampling, 128, true);
    const auto & rule = session.grammar();
    // The native sampler pre-fills the assistant prefix before the first sampled token.
    // Close an open reasoning block with the configured forced tokens for this example.
    std::string prefix = sampling.generation_prompt;
    const auto & start = session.thinking_start_tag();
    if (!start.empty() && prefix.find(start) != std::string::npos) {
        for (auto token : sampling.reasoning_budget_forced)
            prefix += common_token_to_piece(vocab, token, true);
    }
    if (accepts(rule, prefix + "{}")) throw std::runtime_error("empty proposal accepted");
    std::ifstream examples("shapes.jsonl");
    std::string text;
    int count = 0;
    size_t longest = 0;
    while (std::getline(examples, text)) {
        if (++count > 21 || text.size() > 1024) throw std::runtime_error("count");
        if (!accepts(rule, prefix + text)) throw std::runtime_error("rejected example " + std::to_string(count));
        if (accepts(rule, prefix + text + "!")) throw std::runtime_error("permitted suffix " + std::to_string(count));
        longest = std::max(longest, common_tokenize(vocab, text, false, false).size());
    }
    const auto reserve = std::max(0, sampling.reasoning_budget_tokens)
                         + sampling.reasoning_budget_forced.size() + 1;  // One end token.
    if (!examples.eof() || count != 21 || !longest || longest + reserve > 128)
        throw std::runtime_error("example count or length");
    std::cout << name << " accepted=" << count << " max_compact_tokens=" << longest
              << " forced_close_tokens=" << sampling.reasoning_budget_forced.size()
              << " reasoning_budget=" << sampling.reasoning_budget_tokens << '\n';
}
}

int main() {
    llama_log_set([](ggml_log_level, const char *, void *) {}, nullptr);
    std::ifstream file("action.schema.json");
    std::string schema((std::istreambuf_iterator<char>(file)), {});
    if (schema.empty() || schema.size() > 8192) return 1;
    int failed = 0;
    for (const auto * name : {"qwen", "lfm3"}) {
        try {
            check(name, schema);
        } catch (const std::exception &) {
            std::cerr << name << " format check failed\n";
            failed = 1;
        }
    }
    return failed;
}

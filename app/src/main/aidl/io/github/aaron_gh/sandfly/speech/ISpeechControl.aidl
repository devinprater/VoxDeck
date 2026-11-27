package io.github.aaron_gh.sandfly.speech;

oneway interface ISpeechControl {
    void speak(String text, boolean interrupt, float rate, float pitch, float volume);
    void stop();
    void setTypingSpoken(boolean spoken);
}

Add-Type -AssemblyName System.Speech
$helixSpeech = New-Object System.Speech.Synthesis.SpeechSynthesizer
try {
    $helixVoice = $helixSpeech.GetInstalledVoices() | Where-Object { $_.VoiceInfo.Culture.Name -like 'en-*' } | Select-Object -First 1
    if (-not $helixVoice) { throw 'An English Windows speech voice is required.' }
    $helixSpeech.SelectVoice($helixVoice.VoiceInfo.Name)
    $helixSpeech.Rate = -1
    $helixSpeech.SetOutputToWaveFile((Join-Path $PSScriptRoot '..\test-results\muse-smoke.wav'))
    $helixSpeech.SpeakSsml('<speak version="1.0" xmlns="http://www.w3.org/2001/10/synthesis" xml:lang="en-US">Questions one and two are based on the following news report.<break time="800ms"/>A new public library opened in the city on Monday. Visitors can borrow books, use computers, and attend free English classes. The library is open every day from nine in the morning until six in the evening.<break time="1200ms"/>Question one.<break time="300ms"/>What can visitors do at the new library?<break time="1200ms"/>Question two.<break time="300ms"/>When does the library close?<break time="1000ms"/></speak>')
} finally {
    $helixSpeech.Dispose()
}

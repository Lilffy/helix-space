import unittest

from fastapi import HTTPException

from app.database import Database
from app.materials import material_preview
import test_segments


def words(text, start):
    return [{"word": value, "start": start + index * 0.2, "end": start + index * 0.2 + 0.1} for index, value in enumerate(text.split())]


def fixture():
    transcript = (words("News report one", 2) + words("Questions one and two are based on the news report", 7)
                  + words("Section B directions", 14) + words("Conversation one", 17)
                  + words("Questions three to five are based on the conversation", 21))
    markers = [{"question_number": 1, "time": 10}, {"question_number": 2, "time": 12},
               {"question_number": 3, "time": 25}, {"question_number": 4, "time": 27}, {"question_number": 5, "time": 28}]
    return transcript, markers


class MaterialParserTests(unittest.TestCase):
    def test_body_prompt_and_each_question_are_independent(self):
        transcript, markers = fixture()
        result = material_preview(transcript, markers, 30)
        segments = result["document"]["segments"]
        intro, first, prompt, q1, q2, section, second, prompt2, q3, q4, q5 = segments
        self.assertEqual((intro['start_time'], intro['end_time'], intro['kind']), (0, 2, 'exam_intro'))
        self.assertEqual((section['start_time'], section['end_time'], section['title']), (14, 17, 'Section B · 题型介绍'))
        self.assertEqual((first["start_time"], first["end_time"], first["part"], first["question_start"]), (2, 7, 'body', None))
        self.assertEqual((prompt['start_time'], prompt['end_time'], prompt['part'], prompt['question_start']), (7, 10, 'prompt', None))
        self.assertEqual((q1['start_time'], q1['end_time'], q1['question_start'], q1['question_end']), (10, 12, 1, 1))
        self.assertEqual((q2['start_time'], q2['end_time']), (12, 14))
        self.assertEqual((second["start_time"], second["end_time"], second["title"]), (17, 21, '对话 1 · 正文'))
        self.assertEqual((prompt2['start_time'], prompt2['end_time']), (21, 25))
        self.assertEqual([(q['start_time'], q['end_time'], q['question_start']) for q in (q3, q4, q5)], [(25, 27, 3), (27, 28, 4), (28, 30, 5)])
        self.assertEqual(result["materials"][6]["title"], "对话 1 · 正文")
        self.assertTrue(all(left['end_time'] == right['start_time'] for left, right in zip(segments, segments[1:])))
        self.assertTrue(all(segment['lead_in_seconds'] == 1 for segment in result['document']['segments']))
        self.assertEqual([marker["question_number"] for marker in result["document"]["question_markers"]], [1, 2, 3, 4, 5])

    def test_question_segments_retain_answering_pause_and_spoken_title(self):
        transcript, markers = fixture()
        transcript += words('Question one What is the answer', 10) + words('Question two Why', 12)
        segments = material_preview(transcript, markers, 30)['document']['segments']
        self.assertEqual(segments[1]['start_time'], 2)  # Includes "News report one".
        self.assertEqual(segments[3]['end_time'], 12)  # Not the last spoken word at 11.1.
        self.assertEqual(segments[4]['end_time'], 14)  # Stop before the Section B directions.
        self.assertEqual(segments[-1]['end_time'], 30)

    def test_hyphenated_and_singular_group_prompts(self):
        transcript = words("Passage one", 1) + words("Question 12 -15 are based on the passage", 5)
        markers = [{"question_number": number, "time": 8 + (number - 12) * 2} for number in range(12, 16)]
        segments = material_preview(transcript, markers, 20)["document"]["segments"]
        self.assertEqual(segments[1]['title'], '篇章 1 · 正文')
        self.assertEqual([segment['question_start'] for segment in segments if segment['part'] == 'question'], [12, 13, 14, 15])

    def test_missing_ambiguous_and_conflicting_evidence_is_rejected(self):
        transcript, markers = fixture()
        cases = [([], markers), (transcript, []),
                 (transcript + words("Questions three to five are based on the conversation", 24), markers),
                 (transcript, markers + [{"question_number": 6, "time": 29}]),
                 (transcript, markers + [{"question_number": 6, "time": 0}]),
                 (transcript, [marker for marker in markers if marker['question_number'] != 4]),
                 (transcript, [{"question_number": 1, "time": 7}, *markers[1:]]),
                 (transcript, [{"question_number": 1, "time": 7.5}, *markers[1:]]),
                 (transcript, [{"question_number": 1, "time": 6}, *markers[1:]]),
                 (transcript, [markers[0], {"question_number": 2, "time": 10}, *markers[2:]])]
        for text, questions in cases:
            with self.assertRaises(HTTPException):
                material_preview(text, questions, 30)

    def test_cet6_long_conversation_passage_and_recording(self):
        transcript = (words('Section A directions', 1) + words('Long conversation one', 3)
                      + words('Questions one to two are based on the long conversation', 8)
                      + words('Section B directions', 15) + words('Listening passage one', 18)
                      + words('Questions three to four are based on the passage', 22)
                      + words('Section C directions', 30) + words('Recording one', 34)
                      + words('Questions five to six are based on the recording you have just heard', 42))
        markers = [{'question_number': number, 'time': moment} for number, moment in
                   [(1, 11), (2, 13), (3, 25), (4, 28), (5, 47), (6, 50)]]
        result = material_preview(transcript, markers, 55, 'cet6')
        segments = result['document']['segments']
        self.assertEqual([segment['title'] for segment in segments if segment['part'] == 'body'],
                         ['对话 1 · 正文', '篇章 1 · 正文', '录音 1 · 正文'])
        self.assertEqual([segment['question_start'] for segment in segments if segment['part'] == 'question'],
                         [1, 2, 3, 4, 5, 6])
        self.assertEqual([segment['title'] for segment in segments if segment['kind'] == 'section_intro'],
                         ['Section A · 题型介绍', 'Section B · 题型介绍', 'Section C · 题型介绍'])
        self.assertEqual([segment['end_time'] for segment in segments if segment['part'] == 'question'],
                         [13, 15, 28, 30, 50, 55])
        self.assertTrue(all(left['end_time'] == right['start_time'] for left, right in zip(segments, segments[1:])))

    def test_cet6_recording_aliases_and_non_exam_rejection(self):
        for spoken_title, spoken_reference, label in [
            ('Lecture one', 'recording', '讲座'),
            ('Talk one', 'talk', '讲话'),
            ('Speech one', 'recording', '讲话'),
            ('Report one', 'report', '报道'),
        ]:
            transcript = words(spoken_title, 1) + words(
                f'Questions one to two are based on the {spoken_reference} you have just heard', 6)
            markers = [{'question_number': 1, 'time': 10}, {'question_number': 2, 'time': 13}]
            result = material_preview(transcript, markers, 20, 'cet6')
            self.assertEqual(result['document']['segments'][1]['title'], f'{label} 1 · 正文')
            self.assertEqual([segment['question_start'] for segment in result['document']['segments']
                              if segment['part'] == 'question'], [1, 2])
        for material_type in ('general', 'gaokao', 'practice', 'talk'):
            with self.assertRaises(HTTPException):
                material_preview(words('Recording one', 1), [{'question_number': 1, 'time': 10}], 20, material_type)


class MaterialApiTests(unittest.TestCase):
    setUp = test_segments.SegmentTests.setUp
    tearDown = test_segments.SegmentTests.tearDown
    add = test_segments.SegmentTests.add

    def test_preview_is_safe_and_saved_questions_have_distinct_owners(self):
        self.client.patch(self.route, json={'material_type': 'cet4'})
        transcript, markers = fixture()
        self.add(0, 30)
        database = Database(self.directory / "helix.sqlite3")
        with database.connect() as connection:
            connection.executemany("INSERT INTO transcript_words (audio_unit_id,position,word,start_time,end_time) VALUES (?,?,?,?,?)",
                [(self.unit["id"], index, word["word"], word["start"], word["end"]) for index, word in enumerate(transcript)])
        # Import markers through the regular segment API to establish assignments.
        original = self.client.put(f"{self.route}/segments", json={"segments": [{"start_time": 0, "end_time": 30}], "question_markers": markers}).json()
        response = self.client.post(f"{self.route}/segments/materials")
        self.assertEqual(response.status_code, 200)
        self.assertEqual(self.client.get(self.route).json(), original)
        saved = self.client.put(f"{self.route}/segments", json=response.json()["document"])
        self.assertEqual(saved.status_code, 200)
        unit = saved.json()
        self.assertEqual(len(unit["segments"]), 11)
        self.assertEqual([marker['segment_id'] for marker in unit['question_markers']], [unit['segments'][index]['id'] for index in [3, 4, 8, 9, 10]])
        self.assertEqual(unit['segments'][0]['playback_start_time'], 0)
        self.assertEqual(unit['segments'][1]['playback_start_time'], 1)
        self.assertEqual(unit['segments'][2]['playback_start_time'], 6)
        self.assertEqual(unit['segments'][3]['playback_start_time'], 9)
        self.assertEqual(unit['segments'][5]['playback_start_time'], 13)
        self.assertEqual(len(set(marker['segment_id'] for marker in unit['question_markers'])), 5)
        self.assertEqual(unit["words"], original["words"])
        with self.client.__class__(test_segments.create_app(self.directory)) as reopened:
            self.assertEqual(reopened.get(self.route).json(), unit)

    def test_missing_question_does_not_overwrite_existing_segments(self):
        self.client.patch(self.route, json={'material_type': 'cet4'})
        transcript, markers = fixture()
        database = Database(self.directory / 'helix.sqlite3')
        with database.connect() as connection:
            connection.executemany('INSERT INTO transcript_words (audio_unit_id,position,word,start_time,end_time) VALUES (?,?,?,?,?)',
                [(self.unit['id'], index, word['word'], word['start'], word['end']) for index, word in enumerate(transcript)])
        original = self.client.put(f'{self.route}/segments', json={
            'segments': [{'start_time': 0, 'end_time': 30}],
            'question_markers': [marker for marker in markers if marker['question_number'] != 4],
        }).json()
        response = self.client.post(f'{self.route}/segments/materials')
        self.assertEqual(response.status_code, 422)
        self.assertIn('题号缺失', response.json()['detail'])
        self.assertEqual(self.client.get(self.route).json(), original)

    def test_missing_transcript_preview_keeps_existing_segments(self):
        self.client.patch(self.route, json={'material_type': 'cet4'})
        original = self.add(0, 30).json()
        self.assertEqual(self.client.post(f"{self.route}/segments/materials").status_code, 422)
        self.assertEqual(self.client.get(self.route).json(), original)

    def test_cet6_preview_round_trip_and_talk_is_not_guessed(self):
        self.client.patch(self.route, json={'material_type': 'cet6'})
        transcript = words('Recording one', 1) + words(
            'Questions one to two are based on the recording you have just heard', 6)
        with Database(self.directory / 'helix.sqlite3').connect() as connection:
            connection.executemany('INSERT INTO transcript_words (audio_unit_id,position,word,start_time,end_time) VALUES (?,?,?,?,?)',
                [(self.unit['id'], index, word['word'], word['start'], word['end']) for index, word in enumerate(transcript)])
        original = self.client.put(f'{self.route}/segments', json={
            'segments': [{'start_time': 0, 'end_time': 30}],
            'question_markers': [{'question_number': 1, 'time': 10}, {'question_number': 2, 'time': 15}],
        }).json()
        preview = self.client.post(f'{self.route}/segments/materials')
        self.assertEqual(preview.status_code, 200)
        self.assertEqual(self.client.get(self.route).json(), original)
        saved = self.client.put(f'{self.route}/segments', json=preview.json()['document']).json()
        self.assertEqual([segment['part'] for segment in saved['segments']],
                         ['whole', 'body', 'prompt', 'question', 'question'])
        self.assertEqual([marker['segment_id'] for marker in saved['question_markers']],
                         [saved['segments'][3]['id'], saved['segments'][4]['id']])
        self.client.patch(self.route, json={'material_type': 'talk'})
        self.assertEqual(self.client.post(f'{self.route}/segments/materials').status_code, 422)
        self.assertEqual(self.client.get(self.route).json()['segments'], saved['segments'])

# Threads extractor plugin for yt-dlp (bundled with SNS cliper, a YTDLnis fork).
# yt-dlp has no built-in Threads extractor. Meta server-renders the full post
# (including CDN media URLs) for link-preview crawlers, so we fetch the post
# page with a Googlebot User-Agent and parse the embedded JSON.
# Supports: single video, single image, carousel (video/image mixed),
# /share/<code> short links (redirect), quoted/reposted media, and text
# posts whose media is a linked inline post (e.g. a linked Instagram reel
# under text_post_app_info/linked_inline_media, media_type 19).
# Only publicly viewable posts work; private/login-gated posts raise a
# clear error. This is inherently fragile if Meta changes the page payload.
import json
import re

from yt_dlp.extractor.common import InfoExtractor
from yt_dlp.utils import ExtractorError, int_or_none, traverse_obj

_GOOGLEBOT_UA = (
    'Mozilla/5.0 (compatible; Googlebot/2.1; +http://www.google.com/bot.html)'
)


def _iter_media(obj):
    """Yield every dict that looks like a Threads media object."""
    if isinstance(obj, dict):
        if obj.get('code') and 'media_type' in obj:
            yield obj
        for v in obj.values():
            yield from _iter_media(v)
    elif isinstance(obj, list):
        for v in obj:
            yield from _iter_media(v)


def _find_main_media(data, wanted_code):
    medias = list(_iter_media(data))
    if not medias:
        return None
    if wanted_code:
        for m in medias:
            if m.get('code') == wanted_code:
                return m
    # /share/ links redirect to the canonical post; its media object is the
    # one embedded under result/data/media. Prefer a media that has actual
    # downloadable content over recommendation items (media_type 19 etc.).
    for m in medias:
        if m.get('media_type') in (1, 2, 8):
            return m
    return medias[0]


def _best_image(media):
    candidates = traverse_obj(media, ('image_versions2', 'candidates')) or []
    candidates = [c for c in candidates if c.get('url')]
    if not candidates:
        return None
    return max(candidates, key=lambda c: (c.get('width') or 0) * (c.get('height') or 0))


def _formats_for(media):
    formats = []
    for v in media.get('video_versions') or []:
        if not v.get('url'):
            continue
        w, h = v.get('width'), v.get('height')
        formats.append({
            'format_id': f"video-{w}x{h}" if w and h else 'video',
            'url': v['url'],
            'ext': 'mp4',
            'width': w,
            'height': h,
            'vcodec': 'h264',
            'acodec': 'aac',
            'format_note': 'Threads video',
        })
    # Only offer the still image when there is no video: a format with
    # vcodec/acodec 'none' is skipped by bv/b/ba selectors, and mixing it
    # into a video post makes format choice confusing. Leave codecs unset
    # so the default selector picks it for image-only posts.
    if not formats:
        img = _best_image(media)
        if img:
            formats.append({
                'format_id': 'image',
                'url': img['url'],
                'ext': 'jpg',
                'width': img.get('width'),
                'height': img.get('height'),
                'format_note': 'Threads image',
            })
    return formats


def _entry_for(media, post, index=None):
    formats = _formats_for(media)
    if not formats:
        return None
    user = traverse_obj(post, ('user', 'username')) or traverse_obj(media, ('user', 'username'))
    caption = traverse_obj(post, ('caption', 'text')) or ''
    title = caption.strip().split('\n')[0][:60] if caption.strip() else f'Threads post by @{user}'
    if index is not None:
        # index first: filename templates truncate long titles from the end,
        # which would otherwise make every carousel file share one name
        title = f'({index + 1}) {title}'
    img = _best_image(media)
    return {
        'id': str(media.get('pk') or media.get('code') or post.get('code')),
        'title': title,
        'description': caption or None,
        'uploader': user,
        'uploader_id': user,
        'timestamp': int_or_none(post.get('taken_at')),
        'thumbnail': img['url'] if img else None,
        'formats': formats,
        'webpage_url': post.get('permalink') or post.get('canonical_url'),
    }


class ThreadsIE(InfoExtractor):
    _VALID_URL = (
        r'https?://(?:www\.)?threads\.(?:net|com)/'
        r'(?:@(?P<user>[^/?#]+)/post/(?P<id>[^/?#]+)'
        r'|t/(?P<t_id>[^/?#]+)'
        r'|share/(?P<share_id>[^/?#]+))'
    )
    _TESTS = [{
        'url': 'https://www.threads.com/share/F3XNPX_sF',
        'info_dict': {'id': 'DhXroX1j14J', 'ext': 'mp4'},
        'params': {'skip_download': True},
    }, {
        # text post (media_type 19) with a linked Instagram reel under
        # text_post_app_info.linked_inline_media
        'url': 'https://www.threads.com/share/FU5J-d3yY',
        'info_dict': {'id': 'DhhVnS2kyuQ', 'ext': 'mp4'},
        'params': {'skip_download': True},
    }]

    def _real_extract(self, url):
        m = self._match_valid_url(url)
        wanted_code = m.group('id') or m.group('t_id')  # None for /share/
        webpage, urlh = self._download_webpage_handle(
            url, wanted_code or m.group('share_id'),
            headers={'User-Agent': _GOOGLEBOT_UA})
        if not wanted_code:
            # /share/<code> redirects to the canonical post; take its code
            # from the final URL so we never grab a reply/recommendation
            final = self._match_valid_url(urlh.url)
            if final:
                wanted_code = final.group('id') or final.group('t_id')

        post = None
        for script in re.findall(
                r'<script type="application/json"[^>]*>(.*?)</script>',
                webpage, re.S):
            if 'media_type' not in script:
                continue
            try:
                data = json.loads(script)
            except ValueError:
                continue
            post = _find_main_media(data, wanted_code)
            if post is not None and (not wanted_code or post.get('code') == wanted_code):
                break
            post = None

        if post is None:
            raise ExtractorError(
                '스레드 게시물을 찾을 수 없습니다. 비공개이거나 로그인이 필요한 '
                '게시물이거나 삭제된 게시물일 수 있습니다. '
                '(Threads post not found: it may be private, login-gated, or deleted.)',
                expected=True)

        # quoted / reposted media lives under text_post_app_info.share_info;
        # a text post (media_type 19) linking an Instagram reel or another
        # post carries that media under text_post_app_info.linked_inline_media
        # (and sometimes share_info.quoted_attachment_post) instead.
        # The post's own media always wins; attachment candidates are only
        # fallbacks, tried in order until one actually yields media (a
        # text-only quoted post must not shadow a linked reel).
        tpa = post.get('text_post_app_info') or {}
        share_info = tpa.get('share_info') or {}
        candidates = [c for c in (share_info.get('quoted_post'),
                                  share_info.get('reposted_post'),
                                  share_info.get('quoted_attachment_post'),
                                  tpa.get('linked_inline_media')) if c]

        def playlist_for(carousel):
            entries = [e for e in (_entry_for(item, post, i)
                                   for i, item in enumerate(carousel)) if e]
            if not entries:
                return None
            user = traverse_obj(post, ('user', 'username'))
            caption = traverse_obj(post, ('caption', 'text')) or ''
            return {
                '_type': 'playlist',
                'id': post.get('code'),
                'title': (caption.strip().split('\n')[0][:120]
                          if caption.strip() else f'Threads post by @{user}'),
                'uploader': user,
                'entries': entries,
            }

        if post.get('carousel_media'):
            result = playlist_for(post['carousel_media'])
            if result:
                return result
            raise ExtractorError('스레드 캐러셀에서 미디어를 찾지 못했습니다.', expected=True)

        entry = _entry_for(post, post)
        if entry is None:
            for cand in candidates:
                if cand.get('carousel_media'):
                    result = playlist_for(cand['carousel_media'])
                    if result:
                        return result
                    continue
                entry = _entry_for(cand, post)
                if entry is not None:
                    break
        if entry is None:
            raise ExtractorError(
                '이 스레드 게시물에는 다운로드할 영상이나 이미지가 없습니다. '
                '(No downloadable video or image in this Threads post.)',
                expected=True)
        entry['id'] = post.get('code') or entry['id']
        return entry

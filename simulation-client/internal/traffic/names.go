package traffic

import (
	"fmt"
	"strings"
)

// The bank seeds customers 1 to TOTAL_USERS with names from these lists
// (SeedUserProfiles in backend/user-service/Program.cs). A test compares the two.
var seededNames = []struct{ locale, first, last string }{
	{"en-US", "olivia emma ava sophia mia charlotte amelia harper liam noah ethan lucas", "smith johnson williams brown miller davis wilson anderson taylor martin thompson clark"},
	{"en-GB", "oliver george harry jack arthur isla freya grace amelia florence", "smith jones taylor brown williams wilson evans thomas roberts walker"},
	{"en-CA", "liam noah william lucas benjamin emma olivia charlotte sophia ava", "smith brown tremblay martin roy wilson taylor campbell anderson lee"},
	{"en-AU", "oliver noah jack henry leo charlotte olivia amelia isla mia", "smith jones williams brown wilson taylor martin anderson thompson white"},
	{"es-MX", "sofia valentina camila regina mateo santiago diego emiliano lucia daniel", "garcia hernandez lopez martinez gonzalez perez rodriguez sanchez ramirez torres"},
	{"es-ES", "lucia sofia martina maria julia hugo martin lucas leo daniel", "garcia rodriguez gonzalez fernandez lopez martinez sanchez perez gomez martin"},
	{"fr-FR", "camille lea chloe manon emma hugo louis gabriel arthur jules", "martin bernard dubois thomas robert richard petit durand leroy moreau"},
	{"de-DE", "emma mia hannah sofia lina ben paul leon finn felix", "muller schmidt schneider fischer weber meyer wagner becker hoffmann schulz"},
	{"it-IT", "giulia sofia aurora alice ginevra leonardo francesco lorenzo alessandro mattia", "rossi russo ferrari esposito bianchi romano colombo ricci marino greco"},
	{"nl-NL", "emma tess sophie julia mila daan sem lucas finn levi", "devries jansen bakker visser smit meijer deboer mulder bos vos"},
	{"sv-SE", "alice elsa maja lilly ella oscar lucas william liam noah", "andersson johansson karlsson nilsson eriksson larsson olsson persson svensson gustafsson"},
	{"pl-PL", "zofia hanna julia maja laura jan antoni jakub aleksander szymon", "nowak kowalski wisniewski wojcik kowalczyk kaminski lewandowski zielinski szymanski dabrowski"},
	{"pt-BR", "ana beatriz mariana laura isabela joao pedro lucas miguel gabriel", "silva santos oliveira souza rodrigues ferreira alves pereira lima gomes"},
	{"ja-JP", "yuki haruto sota yuto ren hina sakura aoi mei rin", "sato suzuki takahashi tanaka watanabe ito yamamoto nakamura kobayashi kato"},
	{"ko-KR", "seojun doyun hajun jiho minjun seoyeon hayoon jia seoah haeun", "kim lee park choi jung kang cho yoon jang lim"},
	{"zh-CN", "wei fang jing lei ming hao chen liang mei yan", "wang li zhang liu chen yang huang zhao wu zhou"},
}

// seededEnglish is how many times en-US comes first in the bank's cycle of locales.
const seededEnglish = 5

// SeededUsername returns the username of seeded customer n, counting from 1.
func SeededUsername(n int) string {
	at := (n - 1) % (len(seededNames) + seededEnglish - 1)
	names := seededNames[max(0, at-seededEnglish+1)]
	first, last := strings.Fields(names.first), strings.Fields(names.last)
	return fmt.Sprintf("%s.%s.%03d", first[n*7%len(first)], last[n*11%len(last)], n)
}

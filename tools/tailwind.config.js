// Настройки Tailwind — те же, что были у CDN-версии в index.html
module.exports = {
    future: { hoverOnlyWhenSupported: true },
    theme: {
        extend: {
            fontFamily: { sans: ['"Google Sans"', 'Roboto', 'system-ui', 'sans-serif'] },
            colors: {
                yx: {
                    bg: '#171719', card: '#191A1E', pill: '#25272D', pillHover: '#30333B', divider: '#26282E',
                    muted: '#8E929B', accent: '#3D7EFF', sheet: '#171719', panel: '#3A3A3C', chip: '#3F4659', chipHover: '#4B5469'
                }
            }
        }
    }
};
